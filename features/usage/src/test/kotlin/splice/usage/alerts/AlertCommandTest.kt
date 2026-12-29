// The operator's own alert program, run for real. It connects back to the test on a socket it holds open for as long as it
// lives, so the test sees from outside whether splice left it running. The message is larger than a pipe holds, so a program
// that doesn't read it is one splice can't finish writing to.
package splice.usage.alerts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket

private const val STOPPED = "it was still running after 10 s and was stopped"

// why: past the largest pipe a kernel gives by default, with room to spare.
private const val LARGE_MESSAGE_CHARS = 1_000_000

// why: a program that is stopped closes its socket at once; one left running holds it for half a minute.
private const val CLOSED_WITHIN_MS = 5_000

class AlertCommandTest {
    /** What splice says of a program that runs [script], and whether the program was gone once it had said it. */
    private fun said(script: String): Pair<String?, Boolean> =
        ServerSocket().use { server ->
            server.soTimeout = CLOSED_WITHIN_MS
            server.bind(InetSocketAddress("127.0.0.1", 0))
            val connected = "exec 3<>/dev/tcp/127.0.0.1/${server.localPort}; $script"
            val said = AlertCommand(listOf("bash", "-c", connected)).say("x".repeat(LARGE_MESSAGE_CHARS))
            server.accept().use { program ->
                program.soTimeout = CLOSED_WITHIN_MS
                said to (program.getInputStream().read() == -1)
            }
        }

    @Test
    fun `a program that never reads its message is stopped at the deadline`() {
        assertEquals(STOPPED to true, said("exec sleep 30"))
    }

    @Test
    fun `a program that closes its input and stays is stopped at the deadline`() {
        assertEquals(STOPPED to true, said("exec 0<&-; exec sleep 30"))
    }

    @Test
    fun `a program that ends without reading its message is judged by its exit`() {
        assertEquals("it exited 3" to true, said("exec 0<&-; exit 3"))
        assertEquals(null to true, said("exec 0<&-; exit 0"))
    }
}
