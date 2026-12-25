// `splice restart` signals a wedged daemon only once it has seen that process hold the port. macOS has no `ss`, so
// there the lookup named nobody and the restart could never stop it.
package splice.lifecycle.restart

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import splice.core.install.HostSystem
import splice.storage.process.ProcessOutcome
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import java.net.InetAddress
import java.net.ServerSocket

class PortLookupTest {
    @Test
    fun `macOS asks lsof, which prints one pid to a line`() {
        val mac = PortLookup(HostSystem("Mac OS X", "aarch64"))

        assertEquals(
            listOf("/usr/sbin/lsof", "-nP", "-iTCP:4100", "-sTCP:LISTEN", "-t"),
            mac.command(4100),
        )
        assertEquals(listOf(812L, 4242L), mac.pids("812\n4242\n"))
        assertEquals(emptyList<Long>(), mac.pids(""))
    }

    @Test
    fun `this host's lookup names the process listening on a port`() {
        val lookup = PortLookup()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { held ->
            val outcome = ProcessRunner().run(ProcessRequest(lookup.command(held.localPort), timeoutMs = 15_000))
            assumeTrue(outcome is ProcessOutcome.Exited, "${lookup.tool} is not installed here")
            val printed = (outcome as? ProcessOutcome.Exited)?.stdout.orEmpty()
            assertEquals(listOf(ProcessHandle.current().pid()), lookup.pids(printed), printed)
        }
    }
}
