package splice.app.cli.status

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.diagnostics.probe.LocalRuntimeReach
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** Status says whether a turn would work, not whether the config is there: a local provider whose runtime does not
 *  answer reads so on its row, and the probe is bounded so status never hangs on a wedged one. Nov 30, 2026: the probe
 *  is asked of the providers, by provider key, at the address each names; these tests asked it of heads, and were
 *  rewritten to providers when heads stopped being rows. */
class RuntimeNotAnsweringStatusTest {
    private fun local(port: Int) = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "http://127.0.0.1:$port/v1",
        auth = AuthConfig(kind = "api-key", env = "TEST_LOCAL_KEY"),
    )

    private val runtimes = mapOf("boreal-rt" to local(8099), "glml-rt" to local(8101))

    /** The gateway's providers for [runtimes]. */
    private val lineup = GatewayLineup(
        listOf(GatewayProvider("boreal-rt", servedModels = 0), GatewayProvider("glml-rt", servedModels = 1)),
    )

    @Test
    fun `a local provider whose runtime does not answer reads so, and the one that answers reads ready`() {
        val answering = LocalHttp { _, url, _ -> LocalHttpReply(200, "{}").takeIf { url.contains(":8101") } }
        val down = LocalRuntimeReach(answering).notAnswering(runtimes)

        assertEquals(mapOf("boreal-rt" to ":8099"), down)
        val lines = StatusTable(CliPalette(ColorDepth.NONE))
            .lines(lineup, StatusReadings(runtimeNotAnswering = down))
        val boreal = lines.single { it.contains("boreal-rt") }
        val glml = lines.single { it.contains("glml-rt") }
        assertTrue(boreal.contains("runtime not answering on :8099"), boreal)
        assertFalse(boreal.contains("ready"), boreal)
        assertTrue(glml.trimEnd().endsWith("ready"), glml)
        assertTrue(boreal.trimStart().first() != glml.trimStart().first(), "the glyph carries the state")
    }

    @Test
    fun `any reply at all counts as answering, a guarded runtime included`() {
        val guarded = LocalHttp { _, _, _ -> LocalHttpReply(401, """{"error":"unauthorized"}""") }

        assertEquals(emptyMap<String, String>(), LocalRuntimeReach(guarded).notAnswering(runtimes))
    }

    @Test
    fun `a wedged runtime cannot hold status past the wait`() {
        val never = CountDownLatch(1)
        val wedged = LocalHttp { _, _, _ ->
            never.await()
            LocalHttpReply(200, "{}")
        }

        val down = assertTimeoutPreemptively(
            Duration.ofSeconds(BOUND_S),
            ThrowingSupplier { LocalRuntimeReach(wedged, waitMs = 300L).notAnswering(runtimes) },
        )

        assertEquals(setOf("boreal-rt", "glml-rt"), down.keys)
    }

    @Test
    fun `providers that are not local runtimes are never probed`() {
        val remote = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "https://api.example.invalid/v1",
            auth = AuthConfig(kind = "api-key", env = "TEST_LOCAL_KEY"),
        )
        val cloud = mapOf("openrouter" to remote)
        val asked = mutableListOf<String>()

        val down = LocalRuntimeReach(
            LocalHttp { _, url, _ ->
                asked += url
                null
            },
        ).notAnswering(cloud)

        assertEquals(emptyMap<String, String>(), down)
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `each distinct runtime is asked once, however many providers share it`() {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val shared = linkedMapOf("boreal" to local(8099), "boreal-second" to local(8099))

        val down = LocalRuntimeReach(
            LocalHttp { _, url, _ ->
                asked += url
                null
            },
        ).notAnswering(shared)

        assertEquals(listOf("http://127.0.0.1:8099/v1/models"), asked.toList())
        assertEquals(mapOf("boreal" to ":8099", "boreal-second" to ":8099"), down)
    }

    @Test
    fun `the reach check sends the provider's bearer key and static headers`() {
        val seenAuth = AtomicReference<String?>()
        val seenHeader = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/v1/models") { exchange ->
                seenAuth.set(exchange.requestHeaders.getFirst("Authorization"))
                seenHeader.set(exchange.requestHeaders.getFirst("X-Team-Tag"))
                val status = if (seenAuth.get() == "Bearer test-secret") 200 else 401
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            start()
        }
        try {
            val keyed = ProviderConfig(
                dialect = Dialect.OPENAI_CHAT,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                auth = AuthConfig(kind = "api-key", env = "TEST_KEYED_LOCAL"),
                extraHeaders = mapOf("X-Team-Tag" to "alpha"),
            )
            val topo = mapOf("rt" to keyed)
            val env = EnvReader(mapOf("TEST_KEYED_LOCAL" to "test-secret")::get)
            val down = LocalRuntimeReach().notAnswering(topo, env)
            assertEquals(emptyMap<String, String>(), down)
            assertEquals("Bearer test-secret", seenAuth.get())
            assertEquals("alpha", seenHeader.get())
        } finally {
            server.stop(0)
        }
    }
}

// Far above the 300 ms wait, far below a hung build: a wedge that is not bounded fails here, not by hanging.
private const val BOUND_S = 10L
