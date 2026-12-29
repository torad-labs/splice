// The heads route carries each local runtime's reach from the daemon's held snapshot: a silent runtime is named, and
// one that answers is unmarked. /health no longer names them (Oct 12): nothing read it there.
package splice.app.probe

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import splice.app.control.ManagedHead
import splice.app.control.RuntimeNotAnswering
import splice.app.control.StandInHead
import splice.app.control.api.HeadResolver
import splice.app.control.api.HeadSignals
import splice.app.control.managedStandIn
import splice.core.testing.TestPorts
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.diagnostics.probe.LocalRuntimeWatch
import splice.diagnostics.testing.checkNow
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration

private const val FIELD = "runtimeNotAnswering"

class RuntimeNotAnsweringHealthTest {
    /** The signals the heads route reads its silent runtimes through. */
    private fun signals(heads: Map<String, ManagedHead>, silent: RuntimeNotAnswering) =
        HeadSignals(heads, silent)

    private val heads = linkedMapOf(
        "boreal" to managedStandIn(StandInHead("boreal")),
        "glml53" to managedStandIn(StandInHead("glml53")),
        "claude" to managedStandIn(StandInHead("claude")),
    )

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
                providers = mapOf("rt-down" to localRuntime(refused), "rt-up" to localRuntime(answering.address.port)),
                heads = linkedMapOf(
                    "boreal" to localRuntimeHead("rt-down", 3108),
                    "glml53" to localRuntimeHead("rt-up", 3111),
                ),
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
