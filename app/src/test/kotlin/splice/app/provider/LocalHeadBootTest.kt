package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.HeadAssembly
import splice.app.head.HeadBoot
import splice.auth.SignInPlanner
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.diagnostics.probe.LocalProbeInputs
import splice.oauth.grok.GrokRefresh
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.nio.file.Path

/** A local head/provider boots even when its user-managed runtime temporarily serves a smaller window or
 *  a different model: the mismatch is logged, declared windows are capped to what the runtime serves, and
 *  no request leaves the local runtime's own address. */
class LocalHeadBootTest {
    private val scope = CoroutineScope(Job())
    private val logs = mutableListOf<String>()
    private val seen = mutableListOf<String>()

    @AfterEach
    fun stop() = scope.cancel()

    private val base = "http://localhost:1/v1"
    private val head = HeadConfig("local", 4601, "claude-local--", "synthetic")

    private fun provider(window: Long? = null) = ProviderConfig(
        Dialect.OPENAI_CHAT,
        base,
        AuthConfig("api-key", env = "TEST_LOCAL_HEAD_BOOT_API_KEY"),
        models = window?.let { listOf(ModelEntry("synthetic", contextWindow = it)) }.orEmpty(),
    )

    /** An Ollama-shaped runtime listing [listed] with [window] tokens; no request may leave localhost:1. */
    private fun runtime(listed: String, window: () -> Long = { 8192L }) = LocalHttp { method, url, _ ->
        seen += "$method $url"
        check(url.startsWith("http://localhost:1/")) { "request left the local runtime: $url" }
        check(!url.endsWith("/chat/completions")) { "boot must never generate a chat request: $url" }
        val path = url.removePrefix("http://localhost:1")
        when ("$method $path") {
            "GET /api/version" -> LocalHttpReply(200, """{"version":"synthetic"}""")
            "GET /v1/models" -> LocalHttpReply(200, """{"data":[{"id":"$listed"}]}""")
            "GET /api/ps" -> LocalHttpReply(200, """{"models":[{"name":"$listed","context_length":${window()}}]}""")
            "POST /api/show" -> LocalHttpReply(200, """{"model_info":{"synthetic.context_length":131072}}""")
            else -> null
        }
    }

    private fun inputs(tempDir: Path, listed: String, window: () -> Long = { 8192L }) = HeadBuildInputs(
        ConfigService(StatePaths(baseOverride = tempDir), envReader = { null }),
        SignInPlanner(),
        localProbe = LocalProbeInputs(runtime(listed, window)),
    )

    private fun arm() = ChatArm(scope, { logs += it }, GrokRefresh(LogSink {}))

    @Test
    fun `a runtime that is up and lists the model builds the head`(@TempDir tempDir: Path) {
        val cfg = provider(window = 8192)
        val ctx = inputs(tempDir, "synthetic").providerContext("local", head, cfg, legacyKnobsGovern = false)

        val wired = arm().chatProvider(ctx, "local")

        assertEquals("http://localhost:1/v1/chat/completions", wired.provider.upstreamUrl)
        assertTrue(logs.any { it.contains("1 row(s) validated") }, "$logs")
        assertTrue(seen.isNotEmpty() && seen.all { it.contains("http://localhost:1/") }, "$seen")
    }

    @Test
    fun `a runtime that lacks the model logs the mismatch and still builds the head`(@TempDir tempDir: Path) {
        val ctx = inputs(tempDir, "other").providerContext("local", head, provider(), legacyKnobsGovern = false)

        val wired = arm().chatProvider(ctx, "local")

        assertEquals("http://localhost:1/v1/chat/completions", wired.provider.upstreamUrl)
        assertTrue(
            logs.any {
                it.contains("'synthetic': not listed by the runtime (listed: other)") &&
                    it.contains("booting anyway")
            },
            "mismatch is logged instead of crashing or refusing boot: $logs",
        )
        assertTrue(seen.all { it.startsWith("GET http://localhost:1/") || it.startsWith("POST http://localhost:1/") })
    }

    @Test
    fun `a row declaring more context than the runtime serves boots cleanly and caps the catalog window`(
        @TempDir tempDir: Path,
    ) {
        var served = 8192L
        val cfg = provider(window = 16384)
        val build = inputs(tempDir, "synthetic") { served }
        val ctx = build.providerContext("local", head, cfg, legacyKnobsGovern = false)
        val live = LiveRosterCatalog(ctx).attached()
        val topology = Topology(providers = mapOf("local" to cfg), heads = mapOf("local" to head))
        val arm = arm()

        val wired = arm.chatProvider(live, "local")

        assertEquals("http://localhost:1/v1/chat/completions", wired.provider.upstreamUrl)
        assertEquals(8192L, live.catalog.contextWindowFor("synthetic"), "never advertise above runtime ceiling")
        assertTrue(
            logs.any {
                it.contains("'synthetic'") && it.contains("runtime serves 8192") && it.contains("booting anyway")
            },
            "the mismatch reaches daemon.log: $logs",
        )

        // HeadBoot never marks the head failed for the mismatch while the runtime still serves it: assembly gets past
        // the provider and fails only where this test stops it.
        var builtFor: String? = null
        val failed = runBlocking {
            HeadBoot().assembleDaemonHeads(
                topology,
                StatePaths(baseOverride = tempDir.resolve("state")),
                mutableMapOf(),
                { logs += it },
                HeadAssembly { key, h, c ->
                    val built = arm.chatProvider(build.providerContext(key, h, c, legacyKnobsGovern = false), key)
                    builtFor = built.provider.upstreamUrl
                    error("stop-after-provider")
                },
            )
        }
        assertEquals(setOf("local"), failed.keys)
        assertEquals("http://localhost:1/v1/chat/completions", builtFor, "the provider was built: $failed")

        // When the local runtime later restarts with the full declared window, the live catalog follows it back up.
        served = 16384L
        build.refreshLocalModels("local", head.servedOn(cfg), cfg)
        assertEquals(16384L, live.catalog.contextWindowFor("synthetic"))
        assertTrue(seen.isNotEmpty() && seen.all { it.contains("http://localhost:1/") }, "$seen")
    }
}
