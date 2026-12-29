// A provider's retry-after-ms can name any number a double holds. One past what a Long of milliseconds holds overflowed
// where it was rounded to whole seconds, so the reply was never read and the turn ended on an ArithmeticException (slop
// record f9:373). Read from a real socket through the client a head posts with.
package splice.upstream.failure

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.upstream.transport.PostContext
import splice.upstream.transport.RecordingWaiter
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamFailed
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.assertEnds
import splice.upstream.transport.fakeAuth
import splice.upstream.transport.posted
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.time.Instant
import kotlin.concurrent.thread
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val POST_TOTAL_MS = 60_000L
private const val LIMITED =
    "HTTP/1.1 429 Too Many Requests\r\nretry-after-ms: 1e20\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

class AbsurdPushbackTest {
    @Test
    fun `a limit whose retry-after-ms no Long holds is read as the longest lift, not lost to an overflow`() {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val _ = thread(isDaemon = true, name = "absurd-pushback-upstream") {
                while (!server.isClosed) {
                    val answered = runCatching { server.accept().use(::refuse) }
                    HandledFailures.recordResult(answered, "test.absurd_pushback.serve")
                }
            }
            val client = UpstreamClient(
                totalTimeoutMs = POST_TOTAL_MS,
                client = UpstreamTransport().defaultClient(POST_TOTAL_MS),
                pacing = RetryPacing(waiter = RecordingWaiter(), wall = WallClock { 0L }),
            )
            val context = PostContext(
                url = "http://127.0.0.1:${server.localPort}/v1/chat/completions",
                auth = fakeAuth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiReplies),
            )

            val ended = assertEnds<UpstreamFailed> {
                runBlocking { client.posted(context, "{}") { error("a refusal streams nothing") } }
            }

            assertEquals(429, ended.evidence.status)
            assertEquals(Instant.EPOCH + Duration.ofDays(365), ended.cause.resumeAt)
        }
    }

    /** Reads one request whole, its two-byte body included, and refuses it. */
    private fun refuse(socket: Socket) {
        val input = socket.getInputStream()
        val request = StringBuilder()
        while (!request.endsWith("\r\n\r\n{}")) {
            val next = input.read()
            check(next >= 0) { "the client hung up mid-request" }
            request.append(next.toChar())
        }
        socket.getOutputStream().write(LIMITED.toByteArray())
    }
}
