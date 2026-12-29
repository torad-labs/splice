// #523: the daemon lock is freed once the heads have handed over, and the next daemon then opens their books. A head
// that cannot hand over in time, or fails to, is stopped whole first: its port no longer answers when the lock goes.
package splice.app.head

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.core.head.TurnRouteLifetime
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

private const val BUDGET_MS = 200L

class HeadHandOverUnfinishedTest {
    /** A head that listens, and hands over as [onRetire] does. Only its stop closes the port. */
    private class ListeningHead(override val key: String, private val onRetire: suspend () -> Int) : TurnRouteLifetime {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port = socket.localPort

        override suspend fun retire(): Int = onRetire()

        override suspend fun stop() = socket.close()
    }

    private fun connect(head: ListeningHead) = Socket(InetAddress.getLoopbackAddress(), head.port).close()

    @Test
    @Timeout(30)
    fun `a head that does not hand over is closed before the hand-over ends, and named`() {
        val wedged = ListeningHead("wedged") { awaitCancellation() }
        val failing = ListeningHead("failing") { throw IOException("no space left") }
        val handing = ListeningHead("handing") { 2 }
        val said = CopyOnWriteArrayList<String>()

        val kept = runBlocking {
            HeadShutdown().retireHeads(listOf(wedged, failing, handing), BUDGET_MS, { said.add(it) }) {}
        }

        assertEquals(2, kept, "the answers of the head that handed over go on")
        connect(handing)
        for (late in listOf(wedged, failing)) {
            assertThrows(ConnectException::class.java, { connect(late) }, late.key)
        }
        assertTrue(said.any { "wedged, failing did not hand over" in it }, "$said")
        runBlocking { handing.stop() }
    }
}
