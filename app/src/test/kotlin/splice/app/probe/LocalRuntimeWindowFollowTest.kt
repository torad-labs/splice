package splice.app.probe

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.HeadBuildInputs
import splice.app.provider.LiveRosterCatalog
import splice.auth.SignInPlanner
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.model.LiveWindows
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.topology.gateway.HeadFallbacks
import splice.core.util.LogSink
import splice.diagnostics.probe.LocalProbeInputs
import splice.diagnostics.probe.LocalRuntimeReach
import splice.diagnostics.probe.LocalRuntimeWatch
import splice.diagnostics.probe.LocalWindowRefresh
import splice.diagnostics.testing.checkNow
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/** #399: the window a local head advertises follows what its runtime serves now, not what it served at boot; and so
 *  does the window of a local provider the gateway serves under a key no head has (Dec 15, 2026). */
class LocalRuntimeWindowFollowTest {
    private val provider = ProviderConfig(
        Dialect.OPENAI_CHAT,
        "http://localhost:1/v1",
        AuthConfig("api-key", env = "TEST_LOCAL_WINDOW_FOLLOW_KEY"),
    )
    private val head = HeadConfig("local", 0, "claude-local--", "synthetic")
    private val topology = Topology(providers = mapOf("local" to provider), heads = linkedMapOf("local" to head))

    /** The Ollama routes of one runtime that serves [window] tokens, or nothing at all while it is [down]. */
    private class Runtime {
        @Volatile var window: Long? = null

        val http = LocalHttp { method, url, _ ->
            val served = window ?: return@LocalHttp null
            when ("$method ${url.substringAfter("http://localhost:1")}") {
                "GET /api/version" -> LocalHttpReply(200, """{"version":"synthetic"}""")
                "GET /v1/models" -> LocalHttpReply(200, """{"data":[{"id":"synthetic"}]}""")
                "GET /api/ps" ->
                    LocalHttpReply(200, """{"models":[{"name":"synthetic","context_length":$served}]}""")
                "POST /api/show" -> LocalHttpReply(200, """{"model_info":{"synthetic.context_length":131072}}""")
                else -> LocalHttpReply(404, "{}")
            }
        }
    }

    @Test
    fun `a runtime that starts after the daemon, then restarts with another window, moves the head's window`(
        @TempDir tempDir: Path,
    ) {
        val runtime = Runtime()
        val inputs = HeadBuildInputs(
            ConfigService(StatePaths(baseOverride = tempDir), envReader = { null }),
            SignInPlanner(),
            localProbe = LocalProbeInputs(runtime.http),
        )
        val ctx = inputs.providerContext("local", head, provider, legacyKnobsGovern = false)
        val advertised = { LiveRosterCatalog(ctx, LiveWindows { null }).current().clientLaunchWindow }
        val watch = LocalRuntimeWatch(
            topology,
            LogSink {},
            LocalWindowRefresh(inputs::refreshLocalModels),
            LocalRuntimeReach(runtime.http, waitMs = 300L),
        )
        val atBoot = advertised()

        runtime.window = 8_192L
        watch.checkNow()
        val afterStart = advertised()
        runtime.window = 32_768L
        watch.checkNow()

        assertNotEquals(8_192L, atBoot, "the runtime was down at boot, so the head held a fallback")
        assertEquals(8_192L, afterStart)
        assertEquals(32_768L, advertised())
    }

    @Test
    fun `a provider the gateway serves with no head of its own follows its runtime, headless or under a renamed head`(
        @TempDir tempDir: Path,
    ) {
        // The gateway serves the model the provider pins, so the window it advertises is that model's.
        val served = provider.copy(pinnedModel = "synthetic")
        val headless = Topology(providers = mapOf("local" to served))
        val renamed = Topology(providers = mapOf("local" to served), heads = linkedMapOf("chat" to head))

        assertEquals(listOf(8_192L, 32_768L), gatewayWindows(headless, tempDir.resolve("headless")))
        assertEquals(
            listOf(8_192L, 32_768L),
            gatewayWindows(renamed, tempDir.resolve("renamed")),
            "a head named chat keeps its own rows, and the gateway keeps the provider's under local",
        )
    }

    @Test
    fun `multiple heads and gateway providers sharing one local runtime ask it once per refresh tick`(
        @TempDir tempDir: Path,
    ) {
        val psCalls = AtomicInteger()
        val http = LocalHttp { method, url, _ ->
            when ("$method ${url.substringAfter("http://localhost:1")}") {
                "GET /api/version" -> LocalHttpReply(200, """{"version":"synthetic"}""")
                "GET /v1/models" -> LocalHttpReply(200, """{"data":[{"id":"synthetic"}]}""")
                // Each /api/ps exchange answers with a distinct window, so two heads asked separately would disagree.
                "GET /api/ps" -> {
                    val window = psCalls.incrementAndGet() * 16_384L
                    LocalHttpReply(200, """{"models":[{"name":"synthetic","context_length":$window}]}""")
                }
                "POST /api/show" -> LocalHttpReply(200, """{"model_info":{"synthetic.context_length":131072}}""")
                else -> LocalHttpReply(404, "{}")
            }
        }
        val served = provider.copy(pinnedModel = "synthetic")
        val secondHead = HeadConfig("local", 0, "claude-other--", "synthetic")
        val shared = Topology(
            providers = mapOf("local" to served),
            heads = linkedMapOf("chat" to head, "other" to secondHead),
        )
        val inputs = HeadBuildInputs(
            ConfigService(StatePaths(baseOverride = tempDir), envReader = { null }),
            SignInPlanner(),
            localProbe = LocalProbeInputs(http),
        )
        val chatCtx = inputs.providerContext("chat", head, served, legacyKnobsGovern = false)
        val otherCtx = inputs.providerContext("other", secondHead, served, legacyKnobsGovern = false)
        val route = HeadFallbacks(shared).routes().getValue("local")
        val gatewayKey = BooksKeys(shared).forProvider("local")
        val gatewayCtx = inputs.gatewayContext(gatewayKey, route, "${PROVIDER_LAYER_PREFIX}local")
        val watch = LocalRuntimeWatch(
            shared,
            LogSink {},
            LocalWindowRefresh(inputs::refreshLocalModels),
            LocalRuntimeReach(http, waitMs = 300L),
        )
        val beforeTick = psCalls.get()
        watch.checkNow()
        val expected = (beforeTick + 1) * 16_384L
        assertEquals(expected, LiveRosterCatalog(chatCtx, LiveWindows { null }).current().clientLaunchWindow)
        assertEquals(expected, LiveRosterCatalog(otherCtx, LiveWindows { null }).current().clientLaunchWindow)
        assertEquals(expected, LiveRosterCatalog(gatewayCtx, LiveWindows { null }).current().clientLaunchWindow)
    }

    /** The window the gateway's provider `local` advertises once its runtime starts with 8192 tokens, then once it
     *  restarts with 32768, the watch ticking after each. */
    private fun gatewayWindows(topology: Topology, state: Path): List<Long> {
        val runtime = Runtime()
        val inputs = HeadBuildInputs(
            ConfigService(StatePaths(baseOverride = state), envReader = { null }),
            SignInPlanner(),
            localProbe = LocalProbeInputs(runtime.http),
        )
        val route = HeadFallbacks(topology).routes().getValue("local")
        val layer = "${PROVIDER_LAYER_PREFIX}local"
        val ctx = inputs.gatewayContext(BooksKeys(topology).forProvider("local"), route, layer)
        val watch = LocalRuntimeWatch(
            topology,
            LogSink {},
            LocalWindowRefresh(inputs::refreshLocalModels),
            LocalRuntimeReach(runtime.http, waitMs = 300L),
        )
        return listOf(8_192L, 32_768L).map { window ->
            runtime.window = window
            watch.checkNow()
            LiveRosterCatalog(ctx, LiveWindows { null }).current().clientLaunchWindow
        }
    }
}
