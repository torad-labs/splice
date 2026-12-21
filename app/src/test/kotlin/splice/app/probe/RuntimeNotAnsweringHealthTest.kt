// The heads route carries each local runtime's reach from the daemon's held snapshot: a silent runtime is named, and
// one that answers is unmarked. /health no longer names them (Oct 12): nothing read it there.
package splice.app.probe

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import splice.app.control.HeadAuthSurface
import splice.app.control.HeadSources
import splice.app.control.ManagedHead
import splice.app.control.RuntimeNotAnswering
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.app.control.api.HeadResolver
import splice.app.control.api.HeadSignals
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.testing.TestPorts
import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.diagnostics.logs.HeadLogSource
import splice.diagnostics.probe.LocalRuntimeWatch
import splice.diagnostics.testing.checkNow
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration

private const val FIELD = "runtimeNotAnswering"

private class UpHead(override val key: String) : Head {
    override val label = key
    override val port = 0
    override suspend fun start() = Unit
    override suspend fun stop() = Unit
    override fun healthSnapshot() = HeadHealth(ok = true, running = true, port = 0, version = "kt-1")
}

class RuntimeNotAnsweringHealthTest {
    private fun managed(key: String) = ManagedHead(
        head = UpHead(key),
        auth = object : splice.core.auth.AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = splice.core.auth.AuthDescription(false, "x", emptyMap())
        },
        sources = HeadSources(
            usage = object : HeadUsageSource {
                override fun snapshot() = UsageView(0L, 0, RateLimitView(0, 0, "0s"))
            },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = "/tmp/x.log"
            },
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        authSurface = HeadAuthSurface(authKind = "x"),
    )

    /** The signals the heads route reads its silent runtimes through. */
    private fun signals(heads: Map<String, ManagedHead>, silent: RuntimeNotAnswering?) =
        HeadSignals(heads, silent ?: RuntimeNotAnswering { emptyMap() })

    private fun local(port: Int) = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "http://127.0.0.1:$port/v1",
        auth = AuthConfig(kind = "api-key", env = "TEST_LOCAL_KEY"),
    )

    private fun head(provider: String, port: Int) = HeadConfig(
        provider = provider,
        port = port,
        discoveryPrefix = "$provider--",
        pinnedModel = "m",
        claude = ClaudeWrapperConfig(command = "claude-$provider"),
    )

    private val heads = linkedMapOf(
        "boreal" to managed("boreal"),
        "glml53" to managed("glml53"),
        "claude" to managed("claude"),
    )

    @Test
    fun `the heads route marks the silent runtime's head and no other`() {
        val silent = signals(heads, RuntimeNotAnswering { mapOf("boreal" to ":8099") })
        val statuses = HeadResolver(heads, silent).headStatuses()
            .associateBy { it.getValue("key").jsonPrimitive.content }
        assertEquals(":8099", statuses.getValue("boreal").getValue(FIELD).jsonPrimitive.content)
        assertNull(statuses.getValue("glml53")[FIELD])
        assertNull(statuses.getValue("claude")[FIELD])
        assertTrue(statuses.getValue("boreal").getValue("running").jsonPrimitive.boolean, "the head itself still runs")
    }

    @Test
    fun `a refused runtime and one that answers, probed for real, read back through the heads route`() {
        val refused = TestPorts.reserve()
        val answering = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        try {
            val topology = Topology(
                providers = mapOf("rt-down" to local(refused), "rt-up" to local(answering.address.port)),
                heads = linkedMapOf("boreal" to head("rt-down", 3108), "glml53" to head("rt-up", 3111)),
            )
            val watch = LocalRuntimeWatch(topology, LogSink {})
            watch.checkNow()
            val silent = RuntimeNotAnswering(watch::notAnswering)
            val bound = Duration.ofMillis(READ_BOUND_MS)
            val statuses = assertTimeoutPreemptively(
                bound,
                ThrowingSupplier { HeadResolver(heads, signals(heads, silent)).headStatuses() },
            )
            val marks = statuses.filter { it.containsKey(FIELD) }
            assertEquals(listOf("boreal"), marks.map { it.getValue("key").jsonPrimitive.content })
            assertEquals(":$refused", marks.single().getValue(FIELD).jsonPrimitive.content)
        } finally {
            answering.stop(0)
        }
    }
}

private const val READ_BOUND_MS = 500L
