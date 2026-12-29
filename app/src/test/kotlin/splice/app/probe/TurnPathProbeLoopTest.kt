// 2026-08-12: the liveness half of the uptime work. The 91h wedge's signature was "accepted but
// never dispatched": connections opened, zero bytes ever came back, while /health stayed green.
// These tests drive the probe against both shapes — a server that ANSWERS (even with an error
// status: a 400 is proof of life) and a server that ACCEPTS-THEN-HANGS (the wedge) — and pin
// that only the second flips the stalled flag, after exactly the threshold, with recovery back.
package splice.app.probe

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.perf.LivenessProbe
import splice.core.testing.TestPorts
import splice.core.util.HandledFailures
import splice.diagnostics.probe.DaemonDraining
import splice.diagnostics.probe.TurnPathProbe
import splice.diagnostics.probe.TurnPathProbeLoop
import splice.diagnostics.testing.watchJob
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val CLOSED_400 = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n" +
    "Connection: close\r\n\r\n"

// Keep the existing per-probe bound; fixture startup and teardown get the same finite guard.
private const val TEST_PROBE_TIMEOUT_MS = 300

// The marked probe has fixed small headers/body; reject malformed framing without an unbounded read.
private const val PROBE_HEADER_BYTES = 1024

class TurnPathProbeLoopTest {

    private val sockets = mutableListOf<ServerSocket>()
    private val logs = mutableListOf<String>()
    private val answeringConnection = AtomicReference<Socket?>(null)
    private val answeringStage = AtomicReference("not started")
    private val answeringFailure = AtomicReference<String?>(null)
    private val answered = AtomicInteger()
    private var answeringThread: Thread? = null
    private val unanswered = CopyOnWriteArrayList<Socket>()
    private var hangingThread: Thread? = null

    @AfterEach
    fun tearDown() {
        sockets.forEach {
            HandledFailures.recordResult(runCatching { it.close() }, "test.turn_probe.close_socket")
        }
        answeringConnection.getAndSet(null)?.close()
        // Its acceptor ends first, so no connection is taken in after the ones it holds are closed.
        hangingThread?.join(TEST_PROBE_TIMEOUT_MS.toLong())
        assertFalse(hangingThread?.isAlive == true, "the hanging fixture's acceptor outlived its listener")
        unanswered.forEach { it.close() }
        answeringThread?.join(TEST_PROBE_TIMEOUT_MS.toLong())
        assertFalse(answeringThread?.isAlive == true) { "answering fixture did not stop: ${answerDiagnostics()}" }
    }

    /** A server that answers every request with an HTTP error — alive, just unhappy.
     *
     *  V4-307: it answers on its accept thread. A thread started per connection could be refused at a
     *  full build scope (one capped at 512 tasks); runCatching kept the loop alive but left that socket
     *  open and unanswered, which the probe reads as exactly the wedge this server exists NOT to be. */
    private fun answeringServer(answer: String = CLOSED_400): Int {
        val ss = ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress()).also(sockets::add)
        val ready = CountDownLatch(1)
        answeringThread = thread(isDaemon = true, name = "turn-probe-answer-accept") {
            answeringStage.set("accepting")
            ready.countDown()
            while (!ss.isClosed) {
                HandledFailures.recordResult(
                    runCatching {
                        ss.accept().use { c ->
                            answeringConnection.set(c)
                            if (ss.isClosed) return@use
                            answeringStage.set("reading request")
                            c.soTimeout = TEST_PROBE_TIMEOUT_MS
                            // TCP read boundaries are not HTTP boundaries. Closing after one read can
                            // leave the POST body unread and reset the client's recovery response.
                            consumeProbe(c.getInputStream().buffered())
                            answeringStage.set("writing response")
                            c.getOutputStream().write(answer.toByteArray())
                            answered.incrementAndGet()
                            answeringStage.set("answered")
                        }
                    }.onFailure { if (!ss.isClosed) answeringFailure.set(it.javaClass.simpleName) },
                    "test.turn_probe.answering_accept",
                )
                answeringConnection.set(null)
            }
        }
        assertTrue(ready.await(TEST_PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)) {
            "answering fixture did not start: ${answerDiagnostics()}"
        }
        return ss.localPort
    }

    private fun consumeProbe(input: InputStream) {
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            check(header.length < PROBE_HEADER_BYTES) { "probe headers exceeded fixture bound" }
            val next = input.read()
            check(next >= 0) { "probe ended before headers" }
            header.append(next.toChar())
        }
        val length = header.lines().single { it.startsWith("Content-Length:", ignoreCase = true) }
            .substringAfter(':').trim().toInt()
        val body = LivenessProbe.PROBE_REQUEST_JSON.toByteArray(Charsets.UTF_8)
        check(length == body.size) { "unexpected probe body length" }
        check(input.readNBytes(length).contentEquals(body)) { "incomplete or unexpected probe body" }
    }

    private fun answerDiagnostics() =
        "stage=${answeringStage.get()}, answered=${answered.get()}, failure=${answeringFailure.get()}, " +
            "thread=${answeringThread?.state}"

    /** The wedge: accepts the connection and never writes a byte. */
    private fun hangingServer(): Int {
        val ss = ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress()).also(sockets::add)
        hangingThread = thread(isDaemon = true, name = "turn-probe-hang-accept") {
            while (!ss.isClosed) {
                HandledFailures.recordResult(
                    // Kept, so it stays open and silent until the teardown: one nobody holds may be closed by the GC.
                    runCatching { unanswered += ss.accept() },
                    "test.turn_probe.hanging_accept",
                )
            }
        }
        return ss.localPort
    }

    private fun probe(port: Int, stalled: ConcurrentHashMap<String, Boolean>) =
        TurnPathProbeLoop(
            "t",
            TurnPathProbe(port, timeoutMs = TEST_PROBE_TIMEOUT_MS),
            stalled,
            { logs.add(it) },
            intervalMs = 10,
        )

    @Test
    fun `the loop marks its POST as non-dispatching without carrying credentials`() {
        val received = CopyOnWriteArrayList<Pair<Map<String, List<String>>, String>>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/messages") { exchange ->
            received += exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() } to
                exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
        }
        server.start()
        try {
            probe(server.address.port, ConcurrentHashMap()).tick()
            val (headers, body) = received.single()
            assertEquals(listOf("1"), headers["x-splice-liveness-probe"])
            assertFalse(headers.containsKey("authorization"))
            assertFalse(headers.containsKey("x-api-key"))
            assertEquals("""{"splice_liveness_probe":true}""", body)
        } finally {
            server.stop(0)
        }
    }

    /** RED before: any bytes at all read as an answer. */
    @Test
    fun `an answer that is not HTTP is no sign of life`() {
        assertFalse(TurnPathProbe(answeringServer("not http\r\n\r\n"), timeoutMs = TEST_PROBE_TIMEOUT_MS).alive())
    }

    @Test
    fun `accepted-but-silent flips stalled at exactly the threshold`() {
        val stalled = ConcurrentHashMap<String, Boolean>()
        val p = probe(hangingServer(), stalled)
        p.tick()
        assertFalse(stalled["t"] == true, "one failure must not stall (transient tolerance)")
        p.tick()
        assertTrue(stalled["t"] == true, "two consecutive hangs are the wedge signature")
        assertEquals(1, logs.count { "TURN PATH STALLED" in it }, "the transition logs once, not per tick")
    }

    @Test
    fun `a planned drain that stops answering is said once and is never a stall`() {
        val stalled = ConcurrentHashMap<String, Boolean>()
        val p = TurnPathProbeLoop(
            "t",
            TurnPathProbe(hangingServer(), timeoutMs = TEST_PROBE_TIMEOUT_MS, draining = DaemonDraining { true }),
            stalled,
            { logs.add(it) },
            intervalMs = 10,
        )
        repeat(4) { p.tick() }
        assertFalse(stalled["t"] == true, "a drain the daemon began is not the wedge")
        assertTrue(logs.none { "STALLED" in it })
        assertEquals(1, logs.count { "draining for a planned stop" in it }, "said once, not per tick")
    }

    @Test
    fun `recovery flips back and logs the transition`() {
        val stalled = ConcurrentHashMap<String, Boolean>()
        val hung = hangingServer()
        val p = probe(hung, stalled)
        repeat(2) { p.tick() }
        assertTrue(stalled["t"] == true)
        // same key, now against a live server — a restart/recovery in place
        val p2 = probe(answeringServer(), stalled)
        p2.tick()
        assertFalse(stalled["t"] == true) { "recovery must clear the flag: ${answerDiagnostics()}, logs=$logs" }
        assertEquals(1, logs.count { "RECOVERED" in it }, "recovery logs the transition once")
    }

    @Test
    fun `nothing listening counts as failure - connection refused is not life`() {
        val dead = TestPorts.reserve()
        val stalled = ConcurrentHashMap<String, Boolean>()
        val p = probe(dead, stalled)
        repeat(2) { p.tick() }
        assertTrue(stalled["t"] == true)
    }

    // F5 (review 2026-08-12): an alarm that cannot report must itself read as an alarm. The probe
    // loop dying left stalled[key] frozen at its last value — false, in the overwhelmingly common
    // case where the head was healthy right up until the probe broke — so /health kept serving
    // ok:true with liveness no longer being measured at all. That is precisely the silent-green
    // wedge the probe was built to kill, resurrected one level up.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a probe loop that dies abnormally marks the head stalled`() = runBlocking {
        val stalled = ConcurrentHashMap<String, Boolean>()
        stalled["t"] = false // healthy right up until the probe breaks — the dangerous case
        val boom = RuntimeException("probe internals exploded")
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(Job() + CoroutineExceptionHandler { _, error -> uncaught += error })
        // A loop whose body throws a non-cancellation error, supervised by the SAME completion
        // handler start() installs. Driven through the real class so the handler under test is
        // the shipped one.
        // An hour between ticks, so the cancel below is the only thing that happens to this loop. At 1 ms
        // the loop's own ticks raced it: two refused probes on port 1 flip stalled[t] to true before
        // cancel() lands, and the assertion blamed the cancel (CI run 36282792630, 2026-09-26).
        val loop = TurnPathProbeLoop(
            "t",
            TurnPathProbe(port = 1),
            stalled = stalled,
            log = { logs += it },
            intervalMs = 3_600_000,
        )
        val job = loop.start(scope)
        job.cancel() // clean shutdown first: cancellation must NOT page
        job.join()
        assertFalse(stalled["t"] == true, "a cancelled probe is an orderly shutdown, not an outage")

        // Now the abnormal death, through the same public seam, in start()'s order: supervised first, then it dies.
        // It dies on this thread, inside start(), so the completion handler has flagged AND logged before the
        // assertions read either. On a pooled dispatcher join() returned once the job's state was final, which
        // kotlinx sets before it runs the handlers, and the log check read between the flag and the log line
        // (CI, 2026-12-15).
        val dying = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) { throw boom }
        loop.watchJob(dying)
        dying.start()
        assertEquals(listOf(boom), uncaught, "the test handler must observe the abnormal failure exactly once")
        assertTrue(stalled["t"] == true, "a dead probe must fail toward alarm, not freeze healthy")
        assertTrue(logs.any { "PROBE DIED" in it }, "the death must be loud in the log")
    }
}
