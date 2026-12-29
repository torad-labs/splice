// A codex peer against an app-server that holds its control socket open and stops reading it: no request waits past its
// own deadline, and the connection ends instead of standing still.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.io.IOException
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

private const val THREAD = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"

class CodexRequestDeadlineTest {
    @TempDir
    lateinit var dir: Path

    private val nothing = buildJsonObject { }

    /** Runs [check] over a connection to a stand-in that does [instead] of reading; its second argument is the reader. */
    private fun connected(
        instead: CodexStandInAppServer.(OutputStream) -> Unit,
        check: suspend CoroutineScope.(CodexRpc, Deferred<String>) -> Unit,
    ) = runBlocking {
        val path = dir.resolve("app-server.sock")
        CodexStandInAppServer(path, THREAD, beforeReading = instead).use {
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            channel.connect(UnixDomainSocketAddress.of(path))
            val socket = CodexSocket(channel)
            assertTrue(socket.handshake())
            val rpc = CodexRpc(socket, Dispatchers.IO)
            val reading = async(Dispatchers.IO) { CodexAppThread(rpc, THREAD).read() }
            try {
                check(rpc, reading)
            } finally {
                rpc.close()
            }
        }
    }

    /** Writes [frame] over and over, never reading, until the client hangs up. */
    private fun untilHungUp(frame: () -> Unit) {
        try {
            while (true) frame()
        } catch (closed: IOException) {
            HandledFailures.record("test.codex_app_server.client_hung_up", closed)
        }
    }

    @Test
    fun `a request the app-server never takes ends at its deadline, and may have reached the thread`() {
        val finished = CompletableFuture<Unit>()
        connected(instead = { finished.get() }) { rpc, reading ->
            val large = buildJsonObject { put("text", "x".repeat(LARGER_THAN_A_SOCKET_HOLDS)) }
            val answer = withTimeout(TEST_DEADLINE_MS) { rpc.request("turn/start", large, 1_000) }
            assertEquals(CodexAnswer.Lost("the app-server did not take turn/start in 1 s", sent = true), answer)
            assertEquals(
                CodexAnswer.Lost("the connection to the app-server had closed", sent = false),
                rpc.request("turn/start", nothing, 1_000),
            )
            withTimeout(TEST_DEADLINE_MS) { reading.await() }
            finished.complete(Unit)
        }
    }

    @Test
    fun `a request still ends at its deadline while the reader is stuck answering a ping`() {
        val ping = byteArrayOf(0x89.toByte(), 125) + ByteArray(125)
        connected(instead = { output -> untilHungUp { output.write(ping) } }) { rpc, _ ->
            val asking = async(Dispatchers.IO) {
                var answer = rpc.request("thread/read", nothing, 500)
                while (answer is CodexAnswer.Lost && answer.sent) answer = rpc.request("thread/read", nothing, 500)
                answer
            }
            assertEquals(
                CodexAnswer.Lost("the connection to the app-server had closed", sent = false),
                withTimeout(TEST_DEADLINE_MS) { asking.await() },
            )
        }
    }

    @Test
    fun `an app-server that asks without reading the refusals loses the connection`() {
        val ask = """{"jsonrpc":"2.0","id":7,"method":"item/commandExecution/requestApproval","params":{}}"""
        connected(instead = { output -> untilHungUp { send(output, ask) } }) { rpc, reading ->
            withTimeout(TEST_DEADLINE_MS) { reading.await() }
            assertEquals(
                CodexAnswer.Lost("the connection to the app-server had closed", sent = false),
                rpc.request("thread/read", nothing, 1_000),
            )
        }
    }
}

// why: a Unix socket holds a few hundred KiB unread; 4 MiB stays under the client's own cap on a message.
private const val LARGER_THAN_A_SOCKET_HOLDS = 4 * 1_048_576

private const val TEST_DEADLINE_MS = 20_000L
