// NEW (review 2026-07-23): HTTP-level integration coverage the PR review flagged as missing —
//   E: a waiter promoted from the InflightGate queue DURING a stop/restart drain meets a closed
//      connection with no HTTP answer, and nothing goes upstream for it;
//   G: count_tokens fast-fails 529, saying splice is short of memory, when the materialization gate is saturated
//      (proves the HTTP route is wired to tryWithLease, not just the primitive);
//   I: upstream x-ratelimit-* headers survive to durable UsageStore state through TurnDriver.
// Each test builds an ISOLATED head so it can stop/restart/hold without disturbing a shared one.
package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.memory.HeapBudget
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.ElapsedClock
import splice.dialect.responses.ReasoningSettings
import splice.head.admission.RequestMaterializationGate
import splice.head.usage.UsageStore
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Ticker
import splice.upstream.memory.JvmHeap
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

private class ReviewFakeAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-rev", "acct-rev")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerReviewTest {

    private lateinit var rig: MockHeadRig
    private val mock get() = rig.mock
    private val client get() = rig.client
    private val tmp get() = rig.tmp

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        rig = MockHeadRig(tempDir)
    }

    @AfterAll
    fun tearDown() = rig.close()

    private fun buildHead(
        gate: InflightGate,
        matGate: RequestMaterializationGate,
        ratelimitFile: Path,
        seams: HeadDeps.HeadSeams = HeadDeps.HeadSeams(),
    ): HeadServer {
        val provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "claudex"),
                catalog = rig.catalog,
                pinnedModel = "gpt-5.6-sol",
                auth = ReviewFakeAuth(),
                locations = ProviderLocations(baseUrl = mock.baseUrl),
                watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
                loginCommand = "claudex login",
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        )
        val id = rig.nextHead()
        return HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                gate = gate,
                log = {},
                seams = seams.copy(requestMaterializationGate = matGate),
            ).copy(
                // This rig keys its store files per head and points the RATE-LIMIT store at a file the
                // assertions read directly, so the default stores would not be the ones under test.
                stores = headStores(tmp, suffix = "-$id")
                    .copy(usageStore = UsageStore(tmp.resolve("usage-$id.json"), ratelimitFile)),
            ),
        )
    }

    @Test
    fun `visible progress opens a silent ordinary and compact stream before the hold bound`() = runBlocking {
        for (compact in listOf(false, true)) {
            val tickGate = CompletableDeferred<Unit>()
            val elapsed = AtomicLong(0)
            val ticker = Ticker {
                tickGate.await()
                yield() // cooperative virtual ticks until the upstream has opened the message
                true
            }
            val head = buildHead(
                InflightGate(maxInflight = { 4 }),
                RequestMaterializationGate(),
                tmp.resolve("rl-progress-$compact.json"),
                HeadDeps.HeadSeams(ticks = HeadDeps.HeadTicks(client = ticker), clock = ElapsedClock(elapsed::get)),
            )
            head.start()
            mock.resetStartHold()
            val progressSeen = CompletableDeferred<Unit>()
            val opened = CompletableDeferred<Long>()
            try {
                val before = mock.upstreamBodies.count { it.first == "holdstart" }
                val scenario = if (compact) "holdstart tasked with summarizing conversations" else "holdstart"
                val turn = async(Dispatchers.IO) { readTurn(head.port, scenario, opened, 0L, progressSeen) }
                assertTrue(becomesTrue(5_000) { mock.upstreamBodies.count { it.first == "holdstart" } > before })
                assertTrue(!opened.isCompleted, "the structural opener is still staged")
                elapsed.set(29_000L)
                tickGate.complete(Unit)
                withTimeout(5_000) { progressSeen.await() }
                assertTrue(opened.isCompleted, "the first visible progress line commits the opener")
                assertEquals(1L, mock.startHoldRelease.count, "no model item arrived before progress")
                mock.startHoldRelease.countDown()
                val body = turn.await()
                assertTrue(body.contains("[splice] No answer from claudex yet"), body)
                assertTrue(body.contains("event: message_stop"), body)
            } finally {
                tickGate.complete(Unit)
                mock.startHoldRelease.countDown()
                head.stop()
            }
        }
    }

    /** Stream a turn line-by-line, completing [opened] the instant message_start lands. */
    private suspend fun readTurn(
        port: Int,
        scenario: String,
        opened: CompletableDeferred<Long>,
        t0: Long,
        progressSeen: CompletableDeferred<Unit>? = null,
    ): String {
        val sb = StringBuilder()
        client.preparePost("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            setBody(scenarioBody(scenario))
        }.execute { resp ->
            val ch = resp.bodyAsChannel()
            while (true) {
                val line = ch.readLine() ?: break
                sb.append(line).append('\n')
                if (!opened.isCompleted && line.contains("event: message_start")) {
                    opened.complete(System.currentTimeMillis() - t0)
                }
                if (progressSeen?.isCompleted == false && line.contains("[splice] No answer from claudex yet")) {
                    progressSeen.complete(Unit)
                }
            }
        }
        return sb.toString()
    }

    private fun scenarioBody(scenario: String) =
        """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,
            "system":"You are a test. SCENARIO:$scenario",
            "messages":[{"role":"user","content":"go"}]}"""

    private suspend fun turn(port: Int, scenario: String): HttpResponse =
        client.post("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            setBody(scenarioBody(scenario))
        }

    private suspend fun countTokens(port: Int): HttpResponse =
        client.post("http://127.0.0.1:$port/v1/messages/count_tokens") {
            header("Content-Type", "application/json")
            setBody("""{"model":"claude-codex--gpt-5.6-sol","messages":[{"role":"user","content":"estimate"}]}""")
        }

    // Decided change, Oct 28 (restart drains moved Haiku and Sonnet sessions onto Opus fallbacks): a stopping head
    // answered a promoted waiter 529, and Claude Code moves a session with a fallback model after three of those. It now
    // meets a closed connection, which Claude Code retries on the same model; it is still bounced, never run.
    @Test
    fun `a waiter promoted during the stop drain is bounced with a closed connection and never runs`() = runBlocking {
        val gate = InflightGate(maxInflight = { 1 }, maxQueued = { 1 })
        val drain = DrainSignal()
        val head = buildHead(
            gate,
            RequestMaterializationGate(),
            tmp.resolve("rl-e.json"),
            HeadDeps.HeadSeams(waiter = drain),
        )
        head.start()
        // Read once, before the restart below rebinds a fresh OS-assigned port: both turns go to this one.
        val port = head.port
        try {
            // req1 holds the one inflight slot until we release the mock latch.
            val req1 = async(Dispatchers.IO) { turn(port, "hold").bodyAsText() }
            assertTrue(becomesTrue(5_000) { gate.snapshot().inflight == 1 }, "req1 should hold the slot")
            // req2 passes the accepting front-door (still accepting), then queues on the full gate.
            val req2 = async(Dispatchers.IO) { rawMessagesAnswer(port, scenarioBody("basic")) }
            assertTrue(becomesTrue(5_000) { gate.snapshot().queued == 1 }, "req2 should fill the queue")

            // Restart flips accepting=false and drains; once the drain is WAITING, release req1 so req2 is
            // promoted DURING the drain — it must be bounced, not run.
            drain.arm()
            val restart = async(Dispatchers.IO) { head.restart() }
            drain.awaitDrain()
            mock.holdRelease.countDown()

            assertEquals("", req2.await(), "a draining head closes the connection and answers no HTTP status")
            val upstream = mock.upstreamBodies.map { (_, body) -> body }
            assertTrue(upstream.none { it.contains("SCENARIO:basic") }, "the bounced turn never went upstream")

            req1.await()
            restart.await()
        } finally {
            head.stop()
        }
    }

    @Test
    fun `count_tokens 529s with the busy shape when the materialization gate is saturated`() = runBlocking {
        val matGate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 208 * 1024 * 1024L))
        val head = buildHead(InflightGate(maxInflight = { 4 }), matGate, tmp.resolve("rl-g.json"))
        head.start()
        val port = head.port
        try {
            // Reserve the whole heap budget so count_tokens fast-fails without reading its body.
            val acquired = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holding = async(Dispatchers.IO) {
                matGate.withLease(32 * 1024 * 1024L) {
                    acquired.complete(Unit)
                    release.await()
                }
            }
            acquired.await()

            val resp = countTokens(port)
            assertEquals(529, resp.status.value)
            val body = resp.bodyAsText()
            assertTrue(body.contains("overloaded_error"), "expected overloaded_error in: $body")
            val said = "[splice] splice is short of memory right now. Claude Code sends this turn again."
            assertTrue(body.contains(said), body)

            release.complete(Unit)
            holding.await()
            // Permit free again → count_tokens succeeds.
            assertEquals(200, countTokens(port).status.value)
        } finally {
            head.stop()
        }
    }

    @Test
    fun `upstream rate-limit headers survive to durable UsageStore state`() = runBlocking {
        val ratelimitFile = tmp.resolve("rl-i.json")
        val head = buildHead(InflightGate(maxInflight = { 4 }), RequestMaterializationGate(), ratelimitFile)
        head.start()
        val port = head.port
        try {
            // A successful turn whose response carries x-ratelimit-* headers.
            assertEquals(200, turn(port, "ratelimit").status.value)
            // head.stop() flushes pending rate-limit state durably to the file.
        } finally {
            head.stop()
        }
        // A FRESH store reading the same file must see the persisted headers — proves the TurnDriver
        // call site, not just persistRateLimit() in isolation.
        val reread = UsageStore(tmp.resolve("usage-reread.json"), ratelimitFile).readRateLimit()
        assertNotNull(reread, "rate-limit state should be durable across a fresh store")
        assertEquals(5000, reread!!.limitTokens)
        assertEquals(1200, reread.remainingTokens)
        assertEquals("6m0s", reread.resetTokens)
    }

    @Test
    fun `a stream torn before any client frame ends as one honest error, not a truncated 200`() =
        runBlocking {
            val head = buildHead(
                InflightGate(maxInflight = { 4 }),
                RequestMaterializationGate(),
                tmp.resolve("rl-h.json"),
            )
            head.start()
            val port = head.port
            try {
                val before = mock.upstreamBodies.count { it.first == "tear" }
                val resp = turn(port, "tear")
                val body = resp.bodyAsText()
                // A non-size upstream tear commits SSE when its error arrives. It MUST become an
                // honest `event: error` frame (StreamTornBeforeClient -> emitConnReset in
                // TurnDriver), never an escaped/truncated 200 with no terminal.
                assertEquals(200, resp.status.value)
                assertTrue(body.contains("overloaded_error"), "expected overloaded_error in: $body")
                assertEquals(1, body.split("event: error").size - 1, "exactly one error event: $body")
                assertTrue(!body.contains("message_stop"), "a torn turn must NOT emit message_stop: $body")
                // An upstream handoff may stage message_start before the tear, so the torn
                // stream can still reach the client as message_start THEN an error frame.
                //
                // Asserting message_start is always PRESENT here is wrong, and shipping that
                // assertion turned CI red (2026-07-27) while passing 3/3 locally. Whether the turn
                // opens at all depends on where the premature EOF surfaces — during upstream
                // response setup (pre-handoff: ensureStarted never runs, no message_start) or during
                // the body stream (post-handoff: it does). That is environment timing, not a
                // contract, so a test that demands one of the two outcomes is a flake.
                //
                // What IS invariant, and what a regression would break: message_start must never
                // arrive AFTER the error frame. Ordering is the contract; presence is a race.
                // The healthy holdstart test above pins delivery of the staged opener as soon as
                // the model starts producing, without waiting for the bounded status hold.
                val startAt = body.indexOf("event: message_start")
                assertTrue(
                    startAt == -1 || startAt < body.indexOf("event: error"),
                    "message_start must never follow the error frame on the torn path: $body",
                )
                // Upstream was hit (the request handed off before tearing). NB: this premature EOF
                // tears the stream before the client saw content, so it is sent fresh as a connection
                // reset is, up to MAX_FRESH_REISSUES; the honest terminal under test here is what
                // the turn ends in once those re-sends tear too.
                assertTrue(mock.upstreamBodies.count { it.first == "tear" } > before, "upstream was attempted")
            } finally {
                head.stop()
            }
        }
}
