// Who sends a request again, on real sockets: RetryEngine alone. OkHttp by itself re-sends a POST whose pooled
// connection broke before the headers, and one answered 408 or 503 with `Retry-After: 0`, in no ledger, counter or
// trace; a body cut before its first byte has no socket class to be known by; and a refusal whose body breaks off is
// still the refusal its status says. Each arm counts the requests the upstream read whole.
package splice.upstream.transport

import kotlinx.coroutines.flow.count
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.util.HandledFailures
import splice.upstream.RetryNotice
import splice.upstream.StreamRead
import splice.upstream.failure.Replies
import splice.upstream.sse.SseReader
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val POST_TOTAL_MS = 60_000L
private const val REPLY_LIMIT_BYTES = 1_024
private const val OK_REPLY = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"
private const val STREAM_HEAD =
    "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"

class UpstreamResendTest {

    private fun client() = UpstreamClient(
        totalTimeoutMs = POST_TOTAL_MS,
        client = UpstreamTransport().defaultClient(POST_TOTAL_MS),
        pacing = RetryPacing(waiter = RecordingWaiter()),
    )

    private suspend fun UpstreamResponse.whole(): String = bodyTextLimited(REPLY_LIMIT_BYTES)

    @Test
    fun `a request whose reused connection resets is sent again by the retry loop, counted and named`() {
        val answers = listOf(Answer(OK_REPLY), Answer("", After.RESET), Answer(OK_REPLY))
        AnsweringUpstream(answers).use { upstream ->
            val client = client()
            val retries = CopyOnWriteArrayList<String>()
            val perf = TurnPerf()

            runBlocking {
                val _ = client.posted(upstream.context(), "{}") { it.whole() }
                assertEquals("{}", client.posted(upstream.context(retries, perf), "{}") { it.whole() })
            }

            assertEquals(listOf(1, 1, 2), upstream.connectionOf.toList(), "the reset one rode the pooled connection")
            assertEquals(2L, perf.count(PerfKeys.ATTEMPTS), "both sends of the second post are its own attempts")
            assertEquals(1, retries.size, "and the one re-send is told: $retries")
            assertTrue(retries.single().startsWith("transport-possible-duplicate"), retries.single())
        }
    }

    @Test
    fun `an answer OkHttp follows up by itself is the retry loop's to send again`() {
        val timedOut = "HTTP/1.1 408 Request Timeout\r\nContent-Length: 0\r\n\r\n"
        val unavailableNow = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n"
        for (refusal in listOf(timedOut, unavailableNow)) {
            AnsweringUpstream(listOf(Answer(refusal), Answer(OK_REPLY))).use { upstream ->
                val perf = TurnPerf()

                val answered = runCatching {
                    runBlocking { client().posted(upstream.context(perf = perf), "{}") { it.whole() } }
                }

                HandledFailures.recordResult(answered, "test.upstream_resend.follow_up")
                val sent = upstream.connectionOf.size.toLong()
                assertEquals(sent, perf.count(PerfKeys.ATTEMPTS), "no send is out of sight after ${refusal.lines()[0]}")
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a stream closed after its headers and before any byte is sent fresh`() {
        val stream = STREAM_HEAD + "f\r\ndata: {\"n\":1}\n\n\r\n0\r\n\r\n"
        AnsweringUpstream(listOf(Answer(STREAM_HEAD, After.CLOSE), Answer(stream))).use { upstream ->
            val retries = CopyOnWriteArrayList<String>()

            val events = runBlocking {
                client().postedRead(upstream.context(retries), "{}") { response -> response.events() }
            }

            assertEquals(1, events, "the second stream answers the turn")
            assertEquals(2, upstream.connectionOf.size)
            assertTrue(retries.single().startsWith("stream torn before first client frame, reissue"), "$retries")
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a stream that closes empty every time is sent fresh twice, then ends as the tear it is`() {
        AnsweringUpstream(listOf(Answer(STREAM_HEAD, After.CLOSE))).use { upstream ->
            val _ = assertEnds<StreamTornBeforeClient> {
                val _ = runBlocking { client().postedRead(upstream.context(), "{}") { response -> response.events() } }
            }

            assertEquals(3, upstream.connectionOf.size, "one send and two fresh ones")
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a refusal whose body breaks off is the refusal its status says, never sent again`() {
        val refusal = "HTTP/1.1 400 Bad Request\r\nContent-Length: 100\r\n\r\nmax_tokens must be a posi"
        AnsweringUpstream(listOf(Answer(refusal, After.CLOSE))).use { upstream ->
            val ended = assertEnds<UpstreamFailed> {
                runBlocking { client().posted(upstream.context(), "{}") { it.whole() } }
            }

            assertEquals(400, ended.evidence.status)
            assertEquals(1, upstream.connectionOf.size, "a refused request is not sent again")
        }
    }

    /** The handler a head runs, as far as this needs it: a tear of the upstream's stream is a value (StreamRead). */
    private suspend fun UpstreamResponse.events(): StreamRead<Int> = try {
        StreamRead.Read(SseReader().sseJsonEvents(bodyChannel()).count())
    } catch (torn: IOException) {
        StreamRead.Torn(torn)
    }

    /** What the upstream does with a connection once it wrote its answer. */
    private enum class After { KEEP, CLOSE, RESET }

    private data class Answer(val text: String, val after: After = After.KEEP)

    /** Answers its nth request, counted across connections, with the nth of [answers], the last one repeating. */
    private class AnsweringUpstream(private val answers: List<Answer>) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val connections = CopyOnWriteArrayList<Socket>()
        private val requests = AtomicInteger()

        /** The connection, counted from 1, each request read whole arrived on. */
        val connectionOf = CopyOnWriteArrayList<Int>()

        init {
            val _ = thread(isDaemon = true, name = "resend-upstream") {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrElse { failure ->
                        HandledFailures.record("test.upstream_resend.accept", failure)
                        null
                    } ?: break
                    connections += socket
                    val connection = connections.size
                    val _ = thread(isDaemon = true) {
                        HandledFailures.recordResult(
                            runCatching { socket.use { serve(it, connection) } },
                            "test.upstream_resend.serve",
                        )
                    }
                }
            }
        }

        fun context(retries: MutableList<String> = mutableListOf(), perf: TurnPerf? = null) = PostContext(
            url = "http://127.0.0.1:${server.localPort}/v1/messages",
            auth = fakeAuth,
            extraHeaders = { emptyMap() },
            replies = Replies(OpenAiReplies),
            recovery = PostRecovery(clientFrameEmitted = { false }),
            observers = PostObservers(perf = perf, onRetry = RetryNotice { retries += it }),
        )

        private fun serve(socket: Socket, connection: Int) {
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream()
            while (true) {
                val length = contentLength(input) ?: return
                val _ = input.readNBytes(length)
                connectionOf += connection
                val answer = answers[minOf(requests.getAndIncrement(), answers.lastIndex)]
                output.write(answer.text.toByteArray())
                output.flush()
                when (answer.after) {
                    After.KEEP -> Unit
                    After.CLOSE -> return
                    After.RESET -> return socket.setSoLinger(true, 0) // the close now sends RST, not FIN
                }
            }
        }

        /** The body length the next request's head states, or null when the peer closed the connection. */
        private fun contentLength(input: InputStream): Int? {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next == -1) return null
                head.append(next.toChar())
            }
            val header = head.lineSequence().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            return header?.substringAfter(':')?.trim()?.toInt() ?: 0
        }

        override fun close() {
            server.close()
            connections.forEach { socket ->
                HandledFailures.recordResult(runCatching { socket.close() }, "test.upstream_resend.close_socket")
            }
        }
    }
}
