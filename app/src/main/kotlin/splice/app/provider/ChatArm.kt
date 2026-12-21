// PORT-OF: splice/app/Daemon.kt (ProviderAssembly.chatProvider) @ ed5c868. ProviderAssembly rejects
// registered incompatible kinds first; this arm selects Grok OAuth and sends unregistered
// api-key/custom kinds to generic Bearer auth. Grok rides this dialect because
// /v1/chat/completions streams the full readable CoT (`reasoning_content`) where the Responses
// summary channel stops mid-reasoning
// (measured 2026-07-18; grok CLI / OpenCode parity).
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.server.DaemonChatServer
import splice.auth.ProviderAccounts
import splice.auth.Wired
import splice.auth.WiredAccounts
import splice.auth.WiredAccountsRead
import splice.core.auth.Credentials
import splice.core.topology.AuthKind
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.util.LogSink
import splice.diagnostics.probe.LocalProbeInputs
import splice.diagnostics.probe.LocalRowsCheck
import splice.diagnostics.probe.RuntimeSlotCount
import splice.diagnostics.probe.SlotTables
import splice.dialect.chat.ChatReadinessProbe
import splice.dialect.chat.OpenAiChatProvider
import splice.dialect.chat.SlotAffinity
import splice.oauth.grok.GrokRefresh
import splice.server.pool.NativeChatProvider
import splice.server.pool.PoolReadiness
import splice.server.pool.UpstreamPools
import splice.server.relay.ChatBodyLimits
import splice.server.relay.ChatEndpoint
import splice.topology.TopologyLoader
import splice.upstream.ChatPoolModels
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import splice.upstream.failure.Replies
import splice.upstream.transport.JdkLocalHttp
import java.nio.file.Paths

internal class ChatArm(
    private val probeScope: CoroutineScope,
    private val log: LogSink,
    private val grokRefresh: GrokRefresh,
    /** Server mode (F4): the pools of the providers that list upstreams, shared by every head of each. */
    private val pools: UpstreamPools = UpstreamPools(probeScope, log),
    /** The Grok sign-ins, held once for every arm that serves Grok (GrokResponsesArm asks the same owner). */
    private val grokAccounts: GrokAccountWiring = GrokAccountWiring(probeScope, log, grokRefresh),
) {
    private val overlay = QuirksOverlay()
    private val probeInputs = LocalProbeInputs()
    private val slotTables = SlotTables(RuntimeSlotCount.Background(probeScope, log))

    // After compatibility validation: Grok OAuth uses refresh-capable auth; unregistered
    // api-key/custom kinds use generic Bearer auth. Grok rides this dialect because
    // /v1/chat/completions streams the full readable CoT (`reasoning_content`) where Responses
    // stops mid-reasoning (measured 2026-07-18; grok CLI / OpenCode parity).
    internal fun chatProvider(ctx: ProviderBuild, label: String): Wired {
        val key = ctx.key
        val providerCfg = ctx.providerCfg
        val accountSource = if (providerCfg.auth.kind == GROK_OAUTH) {
            val primaryPath = Paths.get(
                TopologyLoader.expandHome(providerCfg.auth.loginFile ?: AuthKind.GrokOAuth.authFile),
            )
            ProviderAccounts(
                grokAccounts.accounts(ctx, primaryPath),
                WiredAccountsRead { grokAccounts.accounts(ctx, primaryPath) },
            )
        } else {
            null
        }
        val accounts = accountSource?.current().orEmpty()
        val auth = accounts.takeIf { it.isNotEmpty() }
            ?.let(WiredAccounts::providerAccount)
            ?.auth
            ?: KeyAuth().of(ctx)
        if (providerCfg.isLocal) reportLocalRuntime(ctx)
        // A provider that is several servers: its turns go where its pool says, and each server's health check carries
        // what a turn carries (the provider's headers and its key as it stands at the check). A completion probe
        // (`[server.probe]`) asks this dialect's minimal completion, with the login a turn sends.
        val quirks = overlay.chatQuirks(providerCfg, key, label)
        val ready = PoolReadiness(ChatReadinessProbe(quirks.maxTokensField), auth, providerCfg.staticHeaders)
        val pool = pools.of(ctx.head.provider, providerCfg, ready) {
            probeInputs.headers(providerCfg, (auth as? ApiKeyAuthProvider)?.keyNow())
        }
        val provider = OpenAiChatProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = key, label = label),
                catalog = ctx.catalog,
                pinnedModel = ctx.head.pinnedModel,
                auth = auth,
                locations = ProviderLocations(baseUrl = providerCfg.baseUrl),
                watchdog = ctx.faultPlan.watchdog,
                loginCommand = ctx.faultPlan.loginCommand,
            ),
            // The profile and its TOML overlay live in QuirksOverlay with the other two dialects
            // (DR-155) — this arm's job is auth selection and provider construction.
            quirks = quirks,
            display = { ctx.cfg.current().showReasoning },
            affinity = slotAffinity(ctx, (auth as? ApiKeyAuthProvider)?.keyNow()),
            replies = chatReplies(providerCfg).words(providerCfg.errorMessages).recording(ctx.head.provider),
            pool = pool,
            poolModels = poolModels(ctx),
        )
        val configured = providerCfg.staticHeaders.takeIf { it.isNotEmpty() }
            ?.let { StaticChatHeaders(provider, it) }
            ?: provider
        if (ctx.head is ServingSelection.Gateway) registerNativeChat(ctx, ready)
        return Wired(configured, auth, accounts, accountSource = accountSource)
    }

    private fun poolModels(ctx: ProviderBuild): ChatPoolModels? {
        if (!ctx.roster.discovered.rosterFor(ctx.key).authoritative) return null
        val provider = ctx.head.provider
        return ChatPoolModels { model -> pools.modelSnapshot(provider)?.translatedCandidates(model) }
    }

    private fun registerNativeChat(ctx: ProviderBuild, ready: PoolReadiness) {
        val provider = ctx.providerCfg
        val cfg = ctx.cfg
        val endpoint = ChatEndpoint(DaemonChatServer(provider.baseUrl, ready::headers), provider.forwarded.carried) {
            val now = cfg.current()
            ChatBodyLimits(now.maxRequestBytes, now.requestReadTimeoutMs)
        }
        pools.nativeChat.register(ctx.head.provider, NativeChatProvider(endpoint, ctx.catalog))
    }

    /** How this head reads its own failures, one line per head: a local runtime's own shapes, xAI's dead token
     *  where the head signs in with xAI's own login, and the Chat standard for every other vendor. */
    private fun chatReplies(providerCfg: ProviderConfig): Replies = when {
        providerCfg.isLocal -> HeadReplies.localChat
        providerCfg.auth.kind == GROK_OAUTH -> HeadReplies.grokChat
        else -> HeadReplies.chat
    }

    /** V4-165: opted in by [providers.<key>.quirks] slot_affinity = true. The slot count comes from the
     *  runtime, read in the background (RuntimeSlotCount), so a head that boots before its server
     *  sends its first turns unpinned. V4-166: one table per runtime, shared by its heads (SlotTables). */
    private fun slotAffinity(ctx: ProviderBuild, bearer: String?): SlotAffinity? {
        if (ctx.providerCfg.quirks.slotAffinity != true) return null
        val http = JdkLocalHttp(probeInputs.headers(ctx.providerCfg, bearer))
        return slotTables.forRuntime(ctx.key, ctx.providerCfg.baseUrl, bearer, http)
    }

    /** A local runtime's transient state (down, unlisted, smaller `--max-model-len`, or another model
     *  currently loaded) is logged, never thrown: the provider still boots, and declared windows are
     *  capped to what the runtime actually serves. */
    private fun reportLocalRuntime(ctx: ProviderBuild) {
        val key = ctx.key
        val providerCfg = ctx.providerCfg
        when (val found = ctx.roster.localRows ?: LocalRowsCheck.Down) {
            LocalRowsCheck.Down -> log(
                "[$key] local runtime at ${providerCfg.baseUrl} is not answering; " +
                    "the head boots, turns fail until it is up\n",
            )
            is LocalRowsCheck.Unlisted -> {
                val where = "${found.runtime.kind.label} at ${providerCfg.baseUrl}"
                log("[$key] local runtime $where answered but its model list did not; the head boots, rows unchecked\n")
            }
            is LocalRowsCheck.Checked -> {
                val runtime = found.runtime
                if (found.refused.isNotEmpty()) {
                    val details = found.refused.joinToString("; ") { "'${it.id}': ${it.reason}" }
                    log(
                        "[$key] local runtime ${runtime.kind.label} at ${providerCfg.baseUrl} differs from " +
                            "declared rows ($details); booting anyway and capping context windows to what " +
                            "the runtime serves\n",
                    )
                    return
                }
                val version = runtime.version?.let { " $it" }.orEmpty()
                log("[$key] local runtime ${runtime.kind.label}$version: ${found.rows.size} row(s) validated\n")
            }
        }
    }
}

/** Makes configured probe headers ride real chat turns too; credential-owned auth always wins. */
private class StaticChatHeaders(
    private val delegate: Provider,
    private val configured: Map<String, String>,
) : Provider by delegate {
    override fun extraHeaders(creds: Credentials): Map<String, String> {
        val authHeader = when (creds) {
            is Credentials.Bearer -> "Authorization"
            is Credentials.ApiKey -> creds.header
            Credentials.ClientForwarded -> null
        }
        val safeConfigured = configured.filterKeys { key ->
            authHeader == null || !key.equals(authHeader, ignoreCase = true)
        }
        return delegate.extraHeaders(creds) + safeConfigured
    }
}
