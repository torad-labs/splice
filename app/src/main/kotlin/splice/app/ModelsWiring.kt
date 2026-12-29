// NEW: compose model listing with the application's configuration, credential readers, and terminal;
// §9i: and each local runtime's own answers for GET /api/models/local.
package splice.app

import splice.auth.StoredModelCredentials
import splice.auth.claude.AddedLoginHeaders
import splice.auth.claude.ClaudeLoginLocations
import splice.core.terminal.TerminalOutput
import splice.core.topology.ApiKeyProviderRegistry
import splice.core.topology.HeadModel
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.util.EnvReader
import splice.core.util.ProcessEnv
import splice.diagnostics.probe.LocalProbeInputs
import splice.models.list.HeldLogin
import splice.models.list.LocalListAuthority
import splice.models.list.LocalRuntimeModel
import splice.models.list.LocalRuntimeReading
import splice.models.list.LocalRuntimes
import splice.models.list.ModelConfiguration
import splice.models.list.ModelConfigurationSource
import splice.models.list.ModelCredentialSource
import splice.models.list.ModelsCommand
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot
import splice.topology.TopologyStatePaths
import splice.upstream.local.LocalRuntimeKind
import splice.upstream.local.LocalRuntimeProbe
import splice.upstream.transport.JdkLocalHttp

internal object ModelsWiring {
    fun declaredHeads(topology: Topology): DeclaredHeads = DeclaredHeads {
        topology.heads.mapValues { (_, head) ->
            val family = topology.providers[head.provider]?.let { ProviderFamilyRule().of(head.provider, it) }
            val tiers = head.tierModels()
            // One row per declared tier: a model behind two tiers is two declared slots.
            val declared = head.models?.flatMap { model ->
                tiers.filterValues { it == model.id }.keys.map { model.copy(slot = it) }
                    .ifEmpty { listOf(model.copy(slot = null)) }
            } ?: tiers.map { (slot, id) -> HeadModel(id, slot) }
            DeclaredHead(head.provider, declared, family)
        }
    }

    fun run(
        args: List<String>,
        env: EnvReader = EnvReader(System::getenv),
        output: TerminalOutput = TerminalOutput(::println),
    ): Boolean {
        val path = TopologyLoader.configPath(env)
        val topology by lazy { TopologyLoader.loadOrMaterialize(path) }
        val credentials = object : ModelCredentialSource by StoredModelCredentials() {
            private val added by lazy {
                val paths = TopologyStatePaths(env).of(topology)
                AddedLoginHeaders(
                    paths.stateDir,
                    declaredHeads(topology),
                    native = ClaudeLoginLocations(paths).read(topology).singleOrNull(),
                )
            }

            override fun heldLogins(key: String): List<HeldLogin> = added.of(BooksKeys(topology).forProvider(key))
        }
        val command = ModelsCommand(
            configuration = ModelConfigurationSource { ModelConfiguration(path.toString(), topology.providers) },
            credentials = credentials,
            output = output,
            listAuthority = AuthoritativeLocalList(),
        )
        return command.models(args, env)
    }
}

/** Boot's rule for an unlisted local row, asked of the runtime itself (LocalRuntimeProbe.detect): Ollama, LM Studio and
 *  vLLM serve from their list, so a row they do not list is refused; a generic OpenAI-compatible server's list is not. */
internal class AuthoritativeLocalList : LocalListAuthority {
    override fun invoke(baseUrl: String): Boolean =
        LocalRuntimeProbe(baseUrl, JdkLocalHttp()).detect()?.kind
            ?.let { kind -> kind != LocalRuntimeKind.OPENAI_COMPATIBLE } == true
}

/** What each local runtime says about itself, read from the runtime the way doctor reads it (LocalRuntimeProbe): its
 *  kind and version, and per listed model the window it serves now, its ceiling and its tool answer. Lists only. */
internal class ProbedLocalRuntimes(
    private val snapshot: TopologySnapshot,
    private val env: EnvReader = ProcessEnv,
) : LocalRuntimes {
    private val inputs = LocalProbeInputs()

    override fun invoke(): List<LocalRuntimeReading> =
        // a provider on loopback that the key registry names, by its key or the family it declares, is that vendor through
        // a proxy, never a runtime of this computer (ProviderFamilyRule, Oct 10): OpenRouter pointed at a stand-in has no
        // Runtime row
        snapshot.read().providers.filter { (key, provider) ->
            provider.isLocal && ApiKeyProviderRegistry.row(provider.family ?: key) == null
        }.map { (key, provider) ->
            // a runtime that asks for a key answers only a request that carries the one a turn would send
            val headers = inputs.headers(provider, inputs.bearer(key, provider, env))
            val probe = LocalRuntimeProbe(provider.baseUrl, JdkLocalHttp(headers))
            val runtime = probe.detect()
            val models = runtime?.let { probe.models(it) }?.map { m ->
                LocalRuntimeModel(m.id, m.contextLength, m.ceiling, m.tools)
            }
            LocalRuntimeReading(key, provider.baseUrl, runtime?.kind?.label, runtime?.version, models)
        }
}
