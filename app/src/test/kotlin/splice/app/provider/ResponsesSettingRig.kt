// One API-key OpenAI Responses head built from splice.toml as the daemon builds it, over a scripted backend: what the
// tests of a head's settings read off its request.
package splice.app.provider

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertTrue
import splice.app.TokenUrlRefreshCall
import splice.core.auth.RefreshAttempt
import splice.core.topology.Topology
import splice.core.topology.TopologyKnobLayer
import splice.core.util.LogSink
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.upstream.Provider
import splice.upstream.transport.UpstreamClient
import java.nio.file.Files
import java.nio.file.Path

/** The head's key and its provider's. */
internal const val SETTING_HEAD = "synthetic-openai"
private const val ANSWER = "synthetic setting answer"

internal object ResponsesSettingRig {
    /** The body of the head's one request, with [settings] written into its splice.toml, after Claude Code sent it
     *  [turn]. */
    suspend fun requestSent(root: Path, settings: String, turn: String): JsonObject {
        Files.createDirectories(root)
        val backend = ScriptedProvider(VirtualTime())
        backend.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val head = HeadServer(
            provider = provider(root, scope, topology(root, backend, settings)),
            listenPort = 0,
            deps = headDeps(tmp = root, upstream = UpstreamClient(totalTimeoutMs = 30_000L))
                .copy(policy = HeadDeps.HeadPolicy(stopDrainMs = 0)),
        )
        try {
            head.start()
            awaitListening(head.port)
            backend.script(reply { responsesAnswer(ANSWER) })
            assertTrue(ask(head.port, turn).contains(ANSWER), "the head answered")
            return Json.parseToJsonElement(backend.requests.single().body).jsonObject
        } finally {
            head.stop()
            backend.stop()
            scope.cancel()
        }
    }

    /** splice.toml holding one API-key OpenAI Responses head over [backend], with [settings] written after it. */
    private fun topology(root: Path, backend: ScriptedProvider, settings: String): Topology {
        val keyFile = Files.writeString(root.resolve("key"), "synthetic-file-key")
        return TopologyLoader.parse(
            """
            |[providers.$SETTING_HEAD]
            |dialect = "openai-responses"
            |base_url = "${backend.baseUrl}/v1"
            |auth = { kind = "api-key", file = "${keyFile.toString().replace("\\", "/")}" }
            |[[providers.$SETTING_HEAD.models]]
            |id = "gpt-synthetic"
            |context_window = 200000
            |[heads.$SETTING_HEAD]
            |provider = "$SETTING_HEAD"
            |port = 31399
            |discovery_prefix = "claude-synthetic--"
            |pinned_model = "gpt-synthetic"
            |$settings
            """.trimMargin(),
        )
    }

    /** The head's provider, built as the daemon builds it, its knobs read through the daemon's layers. */
    private fun provider(root: Path, scope: CoroutineScope, topology: Topology): Provider {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val config = ConfigService(
            paths,
            headOverrides = TopologyKnobLayer(topology).configOverrides(),
            perHeadOverrides = topology.heads.mapValues { (_, head) -> head.overrides },
            envReader = { null },
        )
        return ProviderAssembly(
            paths,
            scope,
            log = LogSink { },
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
        ).providersOf(setOf(SETTING_HEAD), topology, config).getValue(SETTING_HEAD)
    }

    /** Sends the head on [port] the request [turn], as Claude Code does, and reads its answer. */
    private suspend fun ask(port: Int, turn: String): String {
        val client = HttpClient(CIO)
        try {
            return client.post("http://127.0.0.1:$port/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                header("x-claude-code-session-id", "synthetic-setting-session")
                setBody(turn)
            }.bodyAsText()
        } finally {
            client.close()
        }
    }
}
