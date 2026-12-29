// A send-queue table that cannot be read says so: read as an empty one, every watched socket fell back to
// the write call alone while the daemon believed a request the upstream stops acknowledging would be cut.
package splice.upstream.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext

class SendQueuesTest {

    @TempDir
    lateinit var dir: Path

    private val logs = CopyOnWriteArrayList<String>()
    private val log = LogSink { logs += it }

    @Test
    fun `a table that stops reading is logged once with its cause, and once when it reads again`() {
        val table = dir.resolve("tcp")
        Files.writeString(table, HEADER + ROW)
        val queues = ProcNetTcp(log, listOf(table))
        assertNotNull(queues.read(), "the table reads")
        assertEquals(emptyList<String>(), logs, "a table that reads says nothing")

        Files.delete(table)
        Files.createDirectory(table)
        repeat(3) { assertNull(queues.read(), "the only table stopped reading") }
        val stopped = logs.single()
        assertTrue("$table could not be read (" in stopped && "until it reads again" in stopped, stopped)

        Files.delete(table)
        Files.writeString(table, HEADER + ROW)
        repeat(2) { assertNotNull(queues.read(), "the table reads again") }
        assertEquals(2, logs.size, "one line for the stop and one for the recovery: $logs")
        assertTrue("$table reads again" in logs.last(), logs.last())

        // A table that is gone altogether stopped reading too; one this system never had is no loss.
        Files.delete(table)
        repeat(3) { assertNull(queues.read(), "the only table is gone") }
        assertTrue(logs.size == 3 && "$table could not be read (" in logs.last(), "$logs")
        Files.writeString(table, HEADER + ROW)
        repeat(2) { assertNotNull(queues.read(), "the table is back") }
        assertTrue(logs.size == 4 && "$table reads again" in logs.last(), "$logs")
        assertNull(ProcNetTcp(log, listOf(dir.resolve("never"))).read())
        assertEquals(4, logs.size, "$logs")
    }

    // The second table is read for a connection the first does not list, so this one asks for such a connection.
    @Test
    fun `one readable table survives failure of the other without empty success`() = connected { socket ->
        val readable = dir.resolve("tcp").also { Files.writeString(it, HEADER + row(socket, queued = 16)) }
        val queues = ProcNetTcp(log, listOf(readable, unreadable("tcp6")))

        val table = queues.readTracked(setOfNotNull(socket.key, SocketKey("7f000001:1", "7f000001:2")))

        assertEquals(16L, table?.unacked(socket), "the readable table's rows are kept")
        assertTrue("tcp6 could not be read (" in logs.single(), "$logs")
    }

    // OkHttp may close a socket twice, and by the second close another one can hold the same two addresses.
    @Test
    fun `a socket closed twice does not take a later one on the same addresses out of the ledger`() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val ledger = SocketLedger()
            val first = CountedSocket(ledger).apply { connect(server.localSocketAddress) }
            val port = first.localPort
            // A reset frees the pair of addresses at once, where an ordinary close would hold it for a minute.
            server.accept().apply { setSoLinger(true, 0) }.close()
            val _ = assertThrows<SocketException> { first.getInputStream().read() }
            first.close()
            CountedSocket(ledger).use { second ->
                second.reuseAddress = true
                second.bind(InetSocketAddress("127.0.0.1", port))
                second.connect(server.localSocketAddress)

                first.close()

                val tls = SSLContext.getDefault().socketFactory.createSocket(second, "127.0.0.1", second.port, false)
                assertSame(second, ledger.find(tls), "the TLS layer's socket is still found by its addresses")
            }
        }
    }

    @Test
    fun `a connection's bytes are found in whichever table lists it`() = connected { socket ->
        val empty = dir.resolve("tcp6").also { Files.writeString(it, HEADER) }
        val listing = dir.resolve("tcp").also { Files.writeString(it, HEADER + row(socket, queued = 4096)) }

        listOf(listOf(empty, listing), listOf(listing, empty)).forEach { tables ->
            val table = ProcNetTcp(log, tables).readTracked(setOfNotNull(socket.key))
            assertEquals(4096L, table?.unacked(socket), "read as $tables")
        }
    }

    // A table that cannot be read matters only to a connection no other table lists: the operator hears of it then.
    @Test
    fun `an unreadable table nothing is waiting on is not reported`() = connected { socket ->
        val listing = dir.resolve("tcp6").also { Files.writeString(it, HEADER + row(socket, queued = 1)) }
        val queues = ProcNetTcp(log, listOf(listing, unreadable("tcp")))

        assertEquals(1L, queues.readTracked(setOfNotNull(socket.key))?.unacked(socket))
        assertEquals(emptyList<String>(), logs)
    }

    /** A counted socket connected over loopback, so it has the addresses a row is matched by. */
    private fun connected(check: (CountedSocket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            CountedSocket(SocketLedger()).use { socket ->
                socket.connect(server.localSocketAddress)
                check(socket)
            }
        }
    }

    /** [socket]'s row as the kernel writes it, holding [queued] unacknowledged bytes. */
    private fun row(socket: CountedSocket, queued: Long): String {
        val loopback = if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) "0100007F" else "7F000001"
        return "   0: $loopback:%04X $loopback:%04X 01 %08X:00000000 00:00000000 00000000  1000        0 1\n"
            .format(socket.localPort, socket.port, queued)
    }

    /** A table path that exists and reports readable, whose read fails: a directory. */
    private fun unreadable(name: String): Path = Files.createDirectory(dir.resolve(name))

    private companion object {
        const val HEADER =
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
        const val ROW =
            "   0: 0100007F:0BB8 0100007F:D431 01 00000010:00000000 00:00000000 00000000  1000        0 1\n"
    }
}
