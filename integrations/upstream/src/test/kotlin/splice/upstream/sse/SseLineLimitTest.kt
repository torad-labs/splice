// The line limit is each line's own, however a provider's bytes are packed: lines that each fit are read when one packet
// carries several of them, and a whole line past the limit ends the read there, after the events before it. Read from a
// real socket through the client a head posts with.
package splice.upstream.sse

import kotlinx.coroutines.flow.count
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.upstream.StreamRead
import splice.upstream.failure.Replies
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostRecovery
import splice.upstream.transport.RecordingWaiter
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.fakeAuth
import splice.upstream.transport.postedRead
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val POST_TOTAL_MS = 60_000L
private const val STREAM_HEAD =
    "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
private const val LINE = "data: {\"n\":1}"
private const val LONGER_LINE = "data: {\"n\":22}"

class SseLineLimitTest {

    /** The events [reader] took from a stream whose whole [body] the upstream wrote at once. */
    private fun read(reader: SseReader, body: String): Int =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val _ = thread(isDaemon = true, name = "sse-line-limit-upstream") {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n{}")) head.append(input.read().toChar())
                    val chunk = "${body.length.toString(radix = 16)}\r\n$body\r\n0\r\n\r\n"
                    socket.getOutputStream().write((STREAM_HEAD + chunk).toByteArray())
                }
            }
            val client = UpstreamClient(
                totalTimeoutMs = POST_TOTAL_MS,
                client = UpstreamTransport().defaultClient(POST_TOTAL_MS),
                pacing = RetryPacing(waiter = RecordingWaiter()),
            )
            val context = PostContext(
                url = "http://127.0.0.1:${server.localPort}/v1/messages",
                auth = fakeAuth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
            )
            runBlocking {
                client.postedRead(context, "{}") { StreamRead.Read(reader.sseJsonEvents(it.bodyChannel()).count()) }
            }
        }

    @Test
    fun `lines that each fit the limit are all read when one packet carries them`() {
        val reader = SseReader(maxLineChars = LINE.length)

        assertEquals(2, read(reader, "$LINE\n\n$LINE\n\n"), "a line of exactly the limit is a legal line")
        assertNull(reader.exceeded?.text)
    }

    @Test
    fun `a whole line past the limit ends the read there, after the events before it`() {
        val reader = SseReader(maxLineChars = LINE.length)

        assertEquals(1, read(reader, "$LINE\n\n$LONGER_LINE\n\n$LINE\n\n"))
        assertEquals("SSE line", reader.exceeded?.kind)
        assertEquals(LONGER_LINE.length, reader.exceeded?.observed, "the limit is told the line it measured")
    }
}
