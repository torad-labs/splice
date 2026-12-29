// The probe client's deadline covers the whole answer. Java 21's request timeout ends at the headers, so a runtime that
// sent them and then stopped held whoever asked it, a head being built at daemon start included.
package splice.upstream.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.core.util.HandledFailures
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val HEAD = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n"

// why: far past the client's own deadline in this test, and far short of the hang it catches.
private const val HANG_BACKSTOP_S = 30L

class JdkLocalHttpTest {

    @Test
    @Timeout(HANG_BACKSTOP_S)
    fun `a server that sends its headers and never its body reads as no answer`() {
        OneAnswer(HEAD).use { server ->
            val http = JdkLocalHttp(timeout = Duration.ofMillis(300))

            assertNull(http("GET", server.url, null))
        }
    }

    @Test
    fun `an answer that comes whole is the reply`() {
        OneAnswer("$HEAD{}").use { server ->
            assertEquals(LocalHttpReply(200, "{}"), JdkLocalHttp()("GET", server.url, null))
        }
    }

    // A probe of several runtimes asks the next one after a null, so it has to see that it was told to stop.
    @Test
    fun `an interrupted request reads as no answer and leaves its thread interrupted`() {
        OneAnswer(HEAD).use { server ->
            val asked = FutureTask {
                val reply = JdkLocalHttp()("GET", server.url, null)
                reply to Thread.currentThread().isInterrupted
            }
            val caller = thread(isDaemon = true, name = "local-http-caller") { asked.run() }
            // Interrupted sooner, while the connection opens, the JDK keeps the flag by itself.
            assertTrue(server.answered.await(HANG_BACKSTOP_S, TimeUnit.SECONDS), "the request never reached the server")
            caller.interrupt()

            val (reply, stillInterrupted) = asked.get(HANG_BACKSTOP_S, TimeUnit.SECONDS)
            assertNull(reply)
            assertTrue(stillInterrupted, "the interrupt was swallowed")
        }
    }

    /** Writes [answer] to every connection as it is accepted and holds it open until closed. */
    private class OneAnswer(private val answer: String) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val connections = CopyOnWriteArrayList<Socket>()

        /** Open once a request was read and [answer] written. */
        val answered = CountDownLatch(1)
        val url = "http://127.0.0.1:${server.localPort}/v1/models"

        init {
            val _ = thread(isDaemon = true, name = "local-http-server") {
                while (!server.isClosed) {
                    val served = runCatching {
                        val socket = server.accept()
                        connections += socket
                        val _ = socket.getInputStream().read()
                        socket.getOutputStream().write(answer.toByteArray())
                        socket.getOutputStream().flush()
                        answered.countDown()
                    }
                    HandledFailures.recordResult(served, "test.local_http.serve")
                }
            }
        }

        override fun close() {
            server.close()
            connections.forEach { socket ->
                HandledFailures.recordResult(runCatching { socket.close() }, "test.local_http.close_socket")
            }
        }
    }
}
