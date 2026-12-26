// NEW: V4-307 — a thread start the host refuses on the upstream path is named by what it stopped, placed
// before or after the send, and survived.
//
// The fault, measured 2026-09-26 in a build scope held at its task ceiling: OkHttp ran each connect as a
// task on its process-wide TaskRunner, whose threads start on demand, and a refused start ("unable to create
// native thread") reached UpstreamClient as IOException("canceled due to java.lang.OutOfMemoryError: …") with
// the error as its cause (RealCall.AsyncCall). Nothing classified an OutOfMemoryError, so the attempt fell to
// the possible-duplicate default though the upstream had accepted nothing; and TaskRunner.startAnotherThread,
// which counts a start before making it, never started another thread, so every later connect in the process
// hung to the turn cap. Okio's timeout watchdog is started the same way, at the first timed read after a
// quiet spell, and so can be refused at a response read, after the upstream took the whole request.
//
// UpstreamClientThreadRefusalTest pins the verdict and the name on the failure OkHttp hands over, through a
// MockEngine, and the refusal at a response read through the real client. The classes after it take a refusal
// that stops something for the whole JVM: OkHttp's task runner made to refuse the threads it starts. Each is a
// fair test only in a JVM where that thread has never started, and leaves it stopped for good, so each runs in
// a JVM of its own (threadRefusalTest, build.gradle.kts), and `test` never runs them. okio's timeouts left off is
// not tested: arranging it needs okio's private watchdog state, and no public path leaves it that way.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.internal.concurrent.TaskRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.opentest4j.AssertionFailedError
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.upstream.RetryNotice
import splice.upstream.codemode.ProcessElapsedNow
import splice.upstream.failure.Replies
import splice.upstream.retry.MAX_ATTEMPTS_OUTSIDE_HOLDS
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

/** The JDK's own text for a thread start the host refused (HotSpot, Linux, JDK 21). */
private const val NATIVE_THREAD_REFUSED =
    "unable to create native thread: possibly out of memory or process/resource limits reached"

/** What OkHttp's AsyncCall hands its callback when the call's thread caught [error] (RealCall.kt:574, 5.3.2). */
private fun okHttpCanceled(error: Throwable): IOException =
    IOException("canceled due to $error").apply { val _ = initCause(error) }

/** A refused start whose stack names the thread it was for, [owner], nearest the refusal. */
private fun refusedFor(owner: String): OutOfMemoryError = OutOfMemoryError(NATIVE_THREAD_REFUSED).apply {
    stackTrace = arrayOf(StackTraceElement(owner, "start", null, -1)) + stackTrace
}

private const val REFUSED = "the host refused splice a new thread (a process or thread limit was reached)"

/** The name of a refusal while OkHttp's task runner starts a thread, which is when a connection joins the pool. */
private const val REFUSED_REASON = REFUSED + ": idle upstream connections are no longer evicted until splice restarts"

/** The name of a refusal at a timed read or write, where okio starts its timeout watchdog. */
private const val OKIO_REFUSED_REASON =
    REFUSED + ": okio's timeouts stay off until splice restarts; splice's own caps still end a stalled turn"

class UpstreamClientThreadRefusalTest {

    private val url = "https://api.example.test/v1"

    /** What OkHttp hands over for a thread refused after the request was written whole: the refusal alone. */
    private val refused = okHttpCanceled(OutOfMemoryError(NATIVE_THREAD_REFUSED))

    /** And for one refused before that, as RequestSendState marks it. */
    private val refusedBeforeSend = okHttpCanceled(RefusedBeforeSend(OutOfMemoryError(NATIVE_THREAD_REFUSED)))

    private fun clientOver(engine: MockEngine) = UpstreamClient(
        totalTimeoutMs = 5_000,
        client = HttpClient(engine),
        pacing = RetryPacing(waiter = RecordingWaiter()),
    )

    private fun ctx(retries: MutableList<String>) =
        PostContext(
            url = url,
            auth = fakeAuth,
            extraHeaders = { emptyMap() },
            replies = Replies(OpenAiReplies),
            observers = PostObservers(onRetry = RetryNotice { retries += it }),
        )

    @Test
    fun `a thread refused before the request was written whole is a connect-phase failure`() {
        assertEquals(TransportFailurePhase.CONNECT, TransportFailures().classifyTransport(refusedBeforeSend))
    }

    @Test
    fun `a thread refused after the request was written whole is a possible duplicate`() {
        val failures = TransportFailures()

        val phase = failures.phaseOf(refused)

        assertEquals(TransportFailurePhase.POST_SEND, phase)
        assertEquals(null, failures.classifyTransport(refused), "no phase of its own: the default's")
    }

    @Test
    fun `a refused thread start is named with what it stopped, read from the thread it was for`() {
        val taskRunner = okHttpCanceled(refusedFor("okhttp3.internal.concurrent.TaskRunner\$RealBackend"))
        val okio = okHttpCanceled(RefusedBeforeSend(refusedFor("okio.AsyncTimeout\$Companion")))

        assertEquals(REFUSED_REASON, TransportFaultLine.of(taskRunner, url))
        assertEquals(OKIO_REFUSED_REASON, TransportFaultLine.of(okio, url))
        assertEquals(REFUSED, TransportFaultLine.of(refused, url), "a thread neither owns is named alone")
    }

    @Test
    fun `a post whose connect was refused a thread retries it by name, never as a possible duplicate`() = runTest {
        val calls = AtomicInteger()
        val engine = MockEngine {
            if (calls.incrementAndGet() == 1) throw refusedBeforeSend
            respond("{}", HttpStatusCode.OK, headersOf())
        }
        val retries = mutableListOf<String>()

        val answer = clientOver(engine).posted(ctx(retries), "{}") { "ok" }

        assertEquals("ok", answer)
        assertEquals(listOf("transport IOException attempt 1/$MAX_ATTEMPTS_OUTSIDE_HOLDS: $REFUSED"), retries)
    }

    @Test
    fun `a post refused on every attempt ends naming the refusal`() = runTest {
        val engine = MockEngine { throw refused }

        val ending = runCatching { clientOver(engine).posted(ctx(mutableListOf()), "{}") { "ok" } }.exceptionOrNull()

        assertTrue(ending is IOException, "the refusal itself ends the post: $ending")
        assertEquals(REFUSED, TransportFaultLine.of(checkNotNull(ending), url))
    }

    // The refusal okio's watchdog start makes at a response read, after the upstream took the request whole
    // (AsyncTimeout.insertIntoQueue starts the watchdog with no handler, okio 3.17.0). The retry sends the
    // request again, so it is a possible duplicate, whatever the refusal was.
    @Test
    fun `a thread refused at the response read, after the upstream took the request, retries as a duplicate`() {
        LoopbackUpstream().use { upstream ->
            val retries = CopyOnWriteArrayList<String>()
            val client = UpstreamClient(
                totalTimeoutMs = REFUSAL_TOTAL_MS,
                client = UpstreamTransport().client(
                    REFUSAL_TOTAL_MS,
                    log = LogSink {},
                    noDelayGuard = AtomicBoolean(true),
                    writeBound = WriteBoundMs { REFUSAL_TOTAL_MS },
                    sockets = UpstreamSockets(factory = FirstReadRefused()),
                ),
                pacing = RetryPacing(waiter = RecordingWaiter()),
                // This checks what the retry is called, so a slow host must not use up the retry budget first.
                clock = ElapsedClock { 0L },
            )

            val answer = runBlocking { client.posted(upstream.context(retries), "{}") { "ok" } }

            assertEquals("ok", answer)
            assertEquals(
                listOf(
                    "transport-possible-duplicate IOException attempt 1/$MAX_ATTEMPTS_OUTSIDE_HOLDS: " +
                        OKIO_REFUSED_REASON,
                ),
                retries,
            )
            assertEquals(2, upstream.requests.get(), "the upstream took the refused attempt's request whole")
        }
    }
}

// V4-307: a post whose connection takes a real refusal. Its own JVM (see the file header).
class RefusedThreadStartPostTest {

    @Test
    @Timeout(CAPS_BACKSTOP_S)
    fun `a post whose connection takes a refused thread start retries it by name and completes`() {
        LoopbackUpstream().use { upstream ->
            // This checks refusal classification and connection reuse, not host scheduling or cold class loading.
            // The transport's socket timeout and the JUnit backstop remain real.
            val client = refusalClient(ElapsedClock { 0L })
            val retries = CopyOnWriteArrayList<String>()
            val restore = refuseTaskRunnerThreads()
            val answer = try {
                runCatching { runBlocking { client.posted(upstream.context(retries), "{}") { "ok" } } }
            } finally {
                restore()
            }

            assertEquals(
                listOf("transport IOException attempt 1/$MAX_ATTEMPTS_OUTSIDE_HOLDS: $REFUSED_REASON"),
                retries,
            )
            assertEquals("ok", answer.getOrThrow())
            assertEquals(1, upstream.accepted.get(), "the retry reused the connection the refused attempt made")
        }
    }
}

/** The same reuse oracle must fail when the refused call's socket is closed before its retry. Own JVM. */
class RefusedConnectionReuseMutationTest {

    @Test
    @Timeout(CAPS_BACKSTOP_S)
    fun `the connection reuse oracle detects a refused retry forced onto a second connection`() {
        LoopbackUpstream().use { upstream ->
            val sockets = CapturedRefusalSockets()
            val client = UpstreamClient(
                totalTimeoutMs = REFUSAL_TOTAL_MS,
                client = UpstreamTransport().client(
                    REFUSAL_TOTAL_MS,
                    log = LogSink {},
                    noDelayGuard = AtomicBoolean(true),
                    writeBound = WriteBoundMs { REFUSAL_TOTAL_MS },
                    sockets = UpstreamSockets(factory = sockets),
                ),
                pacing = RetryPacing(waiter = RecordingWaiter()),
                clock = ElapsedClock { 0L },
            )
            val retries = CopyOnWriteArrayList<String>()
            val context = upstream.context().copy(
                observers = PostObservers(
                    onRetry = RetryNotice { reason ->
                        retries += reason
                        check(reason == "transport IOException attempt 1/$MAX_ATTEMPTS_OUTSIDE_HOLDS: $REFUSED_REASON")
                        sockets.closeRefusedConnection()
                    },
                ),
            )
            val restore = refuseTaskRunnerThreads()
            val answer = try {
                runCatching { runBlocking { client.posted(context, "{}") { "ok" } } }
            } finally {
                restore()
            }

            assertEquals(
                listOf("transport IOException attempt 1/$MAX_ATTEMPTS_OUTSIDE_HOLDS: $REFUSED_REASON"),
                retries,
            )
            assertEquals("ok", answer.getOrThrow())
            assertEquals(2, sockets.created.get(), "the retry really connected again")
            assertEquals(1, upstream.requests.get(), "the refused attempt still sent no request")
            val rejected = assertThrows<AssertionFailedError> {
                assertEquals(1, upstream.accepted.get(), "the retry reused the connection the refused attempt made")
            }
            assertEquals(1, rejected.expected.value)
            assertEquals(2, rejected.actual.value)
        }
    }
}

/** Captures only the synthetic transport's sockets; closing at onRetry precedes pool reuse planning. */
private class CapturedRefusalSockets : SocketFactory() {
    private var first: Socket? = null
    val created = AtomicInteger()

    override fun createSocket(): Socket = Socket().also { socket ->
        if (created.incrementAndGet() == 1) first = socket
    }

    fun closeRefusedConnection() {
        check(created.get() == 1) { "the mutation must run before the retry opens a socket" }
        checkNotNull(first).close()
    }

    override fun createSocket(host: String, port: Int): Socket = unconnectedOnly()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        unconnectedOnly()
    override fun createSocket(host: InetAddress, port: Int): Socket = unconnectedOnly()
    override fun createSocket(host: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        unconnectedOnly()

    private fun unconnectedOnly(): Nothing = throw UnsupportedOperationException("OkHttp asks for unconnected sockets")
}

// V4-307: the posts after a real refusal. Its own JVM (see the file header).
//
// Every post here reads the upstream's reply to its end, as the real consumer does (SseReader reads until the
// channel ends), and that is what makes the connection count a fact about the pool and not about the scheduler.
// OkHttp puts a connection back in the pool the moment its reply has been read whole, on the thread that read it
// and before the reader sees the end. A handler that returns with the reply unread (`{ "ok" }`, as this test did)
// leaves the connection to a race instead: ktor 3.6.1's HttpStatement.cleanup cancels the call of a reply whose
// body channel was not read to its end (3.6.0 completed the call and cancelled only the channel, so OkHttp's
// body close drained up to 100 ms), and the cancel closes the socket (RealCall.cancel -> RealConnection.cancel)
// unless ktor's body pump, a virtual thread of its own, has already taken the reply off the wire. Idle, the pump
// usually wins. On a loaded host it can lose, and then the next post finds its connection closed and dials a
// second one: correct, because a connection whose reply was abandoned unread cannot be trusted with another
// request, and nothing a test should count on either way.
class AfterRefusedThreadStartTest {

    @Test
    fun `posts after a refused thread start still connect, over one pooled connection`() {
        LoopbackUpstream().use { upstream ->
            val client = refusalClient()
            val restore = refuseTaskRunnerThreads()
            try {
                HandledFailures.recordResult(
                    runCatching { runBlocking { client.posted(upstream.context(), "{}") { it.readWhole() } } },
                    "test.thread_refusal.refused_post",
                )
            } finally {
                restore()
            }

            val after = List(3) {
                runCatching { runBlocking { client.posted(upstream.context(), "{}") { it.readWhole() } } }
                    .getOrElse { failure -> failure.toString() }
            }

            assertEquals(List(3) { LOOPBACK_REPLY }, after, "a refused start must not end the process's connects")
            // The refusal also ends idle eviction for the process; what bounds the pool then is reuse, which
            // OkHttp tries before any new connect (RealRoutePlanner.plan), so these posts share one connection.
            assertEquals(1, upstream.accepted.get(), "sequential posts after the refusal share one connection")
        }
    }
}

/** The reply, read to its end. */
private suspend fun UpstreamResponse.readWhole(): String = bodyTextLimited(LOOPBACK_REPLY_READ_LIMIT)

/** What [LoopbackUpstream] answers every request with. */
private const val LOOPBACK_REPLY = "{}"

private const val LOOPBACK_REPLY_READ_LIMIT = 1_024

private fun refusalClient(clock: ElapsedClock = ProcessElapsedNow()) = UpstreamClient(
    totalTimeoutMs = REFUSAL_TOTAL_MS,
    client = UpstreamTransport().defaultClient(REFUSAL_TOTAL_MS),
    pacing = RetryPacing(waiter = RecordingWaiter()),
    clock = clock,
)

/** Long enough for a loopback post, short enough that a post hung on a dead connect fails the test quickly. */
private const val REFUSAL_TOTAL_MS = 5_000L

// why: how long a refused-start post may take before the suite calls it hung; far short of the hang it catches.
private const val CAPS_BACKSTOP_S = 30L

/**
 * Makes OkHttp's process-wide task runner refuse every thread it starts until the returned function
 * restores it, the way the build scope at its task ceiling refused one. Fair only while that task runner
 * has never started a thread in this JVM, which it checks by name.
 */
private fun refuseTaskRunnerThreads(): () -> Unit {
    val executor = (TaskRunner.INSTANCE.backend as TaskRunner.RealBackend).executor
    check(executor.largestPoolSize == 0) {
        "OkHttp's task runner has already started a thread in this JVM, so it cannot be made to refuse its " +
            "first; this class needs a JVM of its own (threadRefusalTest)"
    }
    val factory = executor.threadFactory
    executor.threadFactory = ThreadFactory { throw OutOfMemoryError(NATIVE_THREAD_REFUSED) }
    return { executor.threadFactory = factory }
}

/** A loopback upstream that reads every request whole over keep-alive and answers it 200,
 *  counting the connections it accepts. The posts are sequential, so it serves each connection on its accept
 *  thread and starts none per connection. */
private class LoopbackUpstream : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    val accepted = AtomicInteger()

    /** Requests it read whole. */
    val requests = AtomicInteger()

    init {
        val _ = thread(isDaemon = true, name = "v4307-loopback-upstream") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrElse { failure ->
                    HandledFailures.record("test.thread_refusal.accept", failure)
                    null
                } ?: break
                val _ = accepted.incrementAndGet()
                HandledFailures.recordResult(
                    runCatching { socket.use(::serveEach) },
                    "test.thread_refusal.serve_connection",
                )
            }
        }
    }

    fun context(retries: MutableList<String> = mutableListOf()) = PostContext(
        url = "http://127.0.0.1:${server.localPort}/v1/messages",
        auth = fakeAuth,
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiReplies),
        observers = PostObservers(onRetry = RetryNotice { retries += it }),
    )

    private fun serveEach(socket: Socket) {
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream()
        while (true) {
            val length = contentLength(input) ?: return
            val _ = input.readNBytes(length)
            val _ = requests.incrementAndGet()
            output.write(ANSWER)
            output.flush()
        }
    }

    /** Reads one request head and answers its Content-Length (0 when it has none), or null once the client
     *  has closed the connection. */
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
    }

    private companion object {
        val ANSWER = (
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${LOOPBACK_REPLY.length}\r\n\r\n" +
                LOOPBACK_REPLY
            ).toByteArray()
    }
}

/** The first read of all its sockets is refused a thread, the way okio refuses one at a response read when its
 *  watchdog cannot start, with the frame that start is made from nearest the refusal (AsyncTimeout.enter ->
 *  insertIntoQueue, okio 3.17.0); every other read goes to the socket. Unconnected sockets only, which is what
 *  OkHttp asks for. */
private class FirstReadRefused : SocketFactory() {
    private val refused = AtomicBoolean()

    override fun createSocket(): Socket = object : Socket() {
        override fun getInputStream(): InputStream = RefusingFirstRead(super.getInputStream(), refused)
    }

    override fun createSocket(host: String, port: Int): Socket = unconnectedOnly()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        unconnectedOnly()

    override fun createSocket(host: InetAddress, port: Int): Socket = unconnectedOnly()

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        unconnectedOnly()

    private fun unconnectedOnly(): Nothing = throw UnsupportedOperationException("OkHttp asks for unconnected sockets")

    private class RefusingFirstRead(input: InputStream, private val refused: AtomicBoolean) : FilterInputStream(input) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (refused.compareAndSet(false, true)) throw refusedFor("okio.AsyncTimeout\$Companion")
            return super.read(b, off, len)
        }
    }
}
