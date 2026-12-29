// The desktop asks each of its clients whether it can handle a request. One that asks and stops reading the answers
// must not hold the connection still: what waits on it ends, and the connection closes.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Path

class CodexIpcControlWriteTest {
    @Test
    fun `a desktop that asks who can handle a request and never reads the answer loses the connection`(
        @TempDir dir: Path,
    ) {
        assertConnectionEnds(dir, """{"type":"client-discovery-request","requestId":"r-1"}""")
    }

    @Test
    fun `a desktop that sends requests and never reads the refusal loses the connection`(@TempDir dir: Path) {
        assertConnectionEnds(dir, """{"type":"request","requestId":"r-1","method":"open-file"}""")
    }

    private fun assertConnectionEnds(dir: Path, asked: String) = runBlocking {
        val address = UnixDomainSocketAddress.of(dir.resolve("ipc.sock"))
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(address)
            Thread { listener.accept().use { desktop -> askUntilHungUp(desktop, asked) } }
                .apply { isDaemon = true }.start()
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            channel.connect(address)
            CodexIpcRpc(CodexIpcSocket(channel), Dispatchers.IO).use { rpc ->
                val reading = async(Dispatchers.IO) { rpc.read() }

                assertEquals(CLOSED, withTimeout(TEST_DEADLINE_MS) { reading.await() })
                val after = rpc.request("initialize", buildJsonObject { }, 0, TEST_DEADLINE_MS)
                assertEquals(CodexIpcAnswer.Lost(CLOSED, sent = false), after)
            }
        }
    }

    /** Sends [asked] over and over, never reading, until the client hangs up. */
    private fun askUntilHungUp(desktop: SocketChannel, asked: String) {
        val payload = asked.toByteArray()
        val frame = ByteBuffer.allocate(Int.SIZE_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size).put(payload)
        try {
            while (true) {
                frame.rewind()
                while (frame.hasRemaining()) desktop.write(frame)
            }
        } catch (closed: IOException) {
            HandledFailures.record("test.codex_ipc.client_hung_up", closed)
        }
    }
}

private const val CLOSED = "the desktop Codex IPC connection closed"

private const val TEST_DEADLINE_MS = 20_000L
