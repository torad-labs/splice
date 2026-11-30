// NEW (2026-09-06): a silent wire carries ping EVENTS. Claude Code 2.1.257's async-agent stall
// watchdog aborts a turn after 600 s with no yielded stream event; the SSE-comment keepalive never
// reaches its parser, a ping event does (its query loop yields every one as progress). Driven
// through the REAL production path: a real HeadServer, a raw client socket, an upstream parked
// after its first delta (SCENARIO:hold), and a ticker the test feeds, so the silent ticks are sent
// rather than waited for (V4-139; it was paced at 10 ms of wall clock).
package splice.head

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.config.ProgressLineOn
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Ticker
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

// ClientChannel's HEARTBEAT_EVERY_TICKS is 15; five heartbeats' worth of silent ticks.
private const val SILENT_TICKS_SENT = 75

private class HeartbeatAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-hb", "acct-hb")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerHeartbeatTest {

    private val mock = MockChatGptUpstream()
    private val port: Int get() = head.port
    private val gate = InflightGate({ 0 })
    private val lines = CopyOnWriteArrayList<String>()
    private lateinit var tmp: Path
    private val ticks = Channel<Unit>(Channel.UNLIMITED)

    @Volatile
    private var statusLineOn = true
    private lateinit var head: HeadServer

    @BeforeAll
    fun setUp(@TempDir dir: Path) = runBlocking {
        tmp = dir
        head = HeadServer(
            provider = TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "codex", label = "claudex"),
                    catalog = ModelCatalog(
                        discoveryPrefix = "claude-codex--",
                        models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                        defaultContextWindow = 272_000,
                    ),
                    pinnedModel = "gpt-5.6-sol",
                    auth = HeartbeatAuth(),
                    locations = ProviderLocations(baseUrl = mock.baseUrl),
                    watchdog = WatchdogBudget(600.seconds, 600.seconds, 900.seconds),
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 900_000),
                gate = gate,
                log = { lines += it },
                // 15 silent ticks = one heartbeat. The TEST supplies the ticks (V4-139): the pinger is
                // the ticker's only consumer (ClientChannel.launchClientPinger), so each tick sent is
                // one cadence step, with no wall-clock pacing at all.
                seams = HeadDeps.HeadSeams(
                    ticks = HeadDeps.HeadTicks(
                        client = Ticker {
                            ticks.receive()
                            true
                        },
                    ),
                ),
            ).copy(policy = HeadDeps.HeadPolicy(progressLine = ProgressLineOn { statusLineOn })),
        )
        head.start()
        awaitListening(port)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        mock.releaseHold()
        head.stop()
        mock.stop()
    }

    private val pingFrame = Regex("event: ping\\ndata: \\{\"type\":\"ping\"\\}")

    private val body = """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
        """"system":"You are a test. SCENARIO:hold","messages":[{"role":"user","content":"go"}]}"""

    /** Everything the socket has delivered so far, appended by a reader thread. */
    private fun drain(input: InputStream, into: StringBuilder) = thread(isDaemon = true) {
        val buf = ByteArray(8192)
        while (true) {
            val n = try {
                input.read(buf)
            } catch (failure: IOException) {
                HandledFailures.record("heartbeat_test.drain", failure, LogSink {})
                -1
            }
            if (n < 0) break
            synchronized(into) { into.append(String(buf, 0, n, Charsets.UTF_8)) }
        }
    }

    /** One counter out of a perf row, a flat JSON object. */
    private fun counter(row: String, name: String): Long? =
        Regex("\"${Regex.escape(name)}\":(\\d+)").find(row)?.groupValues?.get(1)?.toLong()

    // A deadline poll, the rule's sanctioned shape: the turn's end lands server-side after the wire
    // closes, with no signal to await.
    private suspend fun waitFor(capMs: Long, cond: () -> Boolean): Boolean {
        val pollMs = 20L
        val deadline = System.currentTimeMillis() + capMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            delay(pollMs)
        }
        return cond()
    }

    @Test
    fun `a wire silent after its first delta carries ping events until the upstream resumes`() = runBlocking {
        mock.resetHold()
        val rowsBefore = perfRows(tmp.resolve("perf.jsonl")).size
        val socket = Socket("127.0.0.1", port)
        val request = "POST /v1/messages HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Authorization: Bearer test-inference-token\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n" + body
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().flush()
        val received = StringBuilder()
        drain(socket.getInputStream(), received)
        fun text() = synchronized(received) { received.toString() }
        fun pingsAfterDelta(): Int {
            val t = text()
            val delta = t.indexOf("event: content_block_delta")
            if (delta < 0) return 0
            return pingFrame.findAll(t.substring(delta)).count()
        }
        assertTrue(
            waitFor(15_000) { text().contains("event: content_block_delta") },
            "the first delta must arrive: ${text()}",
        )
        // The upstream is parked after that delta, so every tick from here on is a silent one:
        // five heartbeats' worth, for an assertion that needs three pings.
        repeat(SILENT_TICKS_SENT) { ticks.trySend(Unit) }
        assertTrue(
            waitFor(10_000) { pingsAfterDelta() >= 3 },
            "the silent wire must carry ping events: ${text()}",
        )
        assertEquals(1L, mock.holdRelease.count, "the upstream is still parked: the pings are the proxy's own")
        mock.releaseHold()
        assertTrue(
            waitFor(15_000) { text().contains("event: message_stop") },
            "the turn still ends cleanly: ${text()}",
        )
        assertTrue(waitFor(5_000) { gate.snapshot().inflight == 0 })
        socket.close()
        val perf = awaitPerfRow(tmp.resolve("perf.jsonl"), rowsBefore) { it.contains("\"outcome\":\"ok\"") }
        assertTrue(perf != null, "this turn's perf row: ${perfRows(tmp.resolve("perf.jsonl"))}")

        // The wait is VISIBLE: the same silence that carries the pings carries splice's own line,
        // and it names what is actually true here — the client has already seen a delta, so this
        // turn is paused mid-answer rather than not started.
        val wire = text()
        assertTrue("[splice] claudex has paused mid-answer" in wire, "the line names the wait it is actually in: $wire")

        // And it costs the model's accounting NOTHING. Every frame the pinger wrote is counted in
        // frames_out and in none of content_frames_out, which is what keeps the idle watchdog on the
        // right tier and leaves G5's pre-content reissue gated on the model alone.
        val framesOut = checkNotNull(counter(perf!!, "frames_out")) { "frames_out missing: $perf" }
        val contentOut = checkNotNull(counter(perf, "content_frames_out")) { "content_frames_out missing: $perf" }
        assertTrue(
            framesOut >= contentOut + 6,
            "the pinger's pings and status lines are frames the client received: $perf",
        )
        assertTrue(
            contentOut <= 12,
            "and none of them may be counted as the model reaching the client: $perf",
        )
    }

    @Test
    fun `the status line follows the knob while the turn waits, with no restart`() = runBlocking {
        mock.resetHold()
        statusLineOn = false
        val socket = Socket("127.0.0.1", port)
        val request = "POST /v1/messages HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Authorization: Bearer test-inference-token\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n" + body
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().flush()
        val received = StringBuilder()
        drain(socket.getInputStream(), received)
        fun text() = synchronized(received) { received.toString() }
        assertTrue(waitFor(15_000) { text().contains("event: content_block_delta") }, "first delta: ${text()}")
        repeat(SILENT_TICKS_SENT) { ticks.trySend(Unit) }
        assertTrue(waitFor(10_000) { pingFrame.findAll(text()).count() >= 3 }, "pings while off: ${text()}")
        assertTrue("[splice]" !in text(), "the line is off, so the silent wire carries pings only: ${text()}")
        // The operator turns it on while this very turn is still parked; the next heartbeat obeys.
        statusLineOn = true
        repeat(SILENT_TICKS_SENT) { ticks.trySend(Unit) }
        assertTrue(
            waitFor(10_000) { "[splice] claudex has paused mid-answer" in text() },
            "turned on mid-turn, the line must reach this turn: ${text()}",
        )
        mock.releaseHold()
        assertTrue(waitFor(15_000) { text().contains("event: message_stop") }, "ends cleanly: ${text()}")
        socket.close()
    }
}
