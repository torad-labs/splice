// The probe behind a held stream: only a refused connection says the upstream is gone. A provider address nothing can
// dial says nothing, and must not end the turn the probe was asked for.
package splice.upstream.transport

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Socket

class ReachabilityProbeTest {

    private fun reachable(url: String): Boolean =
        runBlocking { UpstreamTransport().reachabilityProbe(url).reachable() }

    @Test
    fun `a refused port reads as gone, and an address nothing can dial does not`() {
        // Bound and never listening, so the port is this test's own and every connection to it is refused.
        Socket().use { held ->
            held.bind(InetSocketAddress("127.0.0.1", 0))
            assertFalse(reachable("http://127.0.0.1:${held.localPort}/v1"))
        }
        assertTrue(reachable("http://bad host/v1"), "a URL that does not parse")
        assertTrue(reachable("http://127.0.0.1:65536/v1"), "a port past the last one")
    }
}
