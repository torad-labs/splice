// NEW (PR 99, the collect-cancellation question): settles whether a client that hangs up
// mid-turn on the stream:false path still gets its turn CANCELLED. Two comments in the tree
// pulled opposite ways — TurnDriver.driveOneTurn says a client disconnect cancels the PARENT
// call and propagates down, while ClientChannel.launchClientPinger records a MEASURED load test
// where slots stayed pinned for the whole watchdog budget with no downstream writes flowing, and
// collect() is by definition a path with no downstream writes flowing. Only an experiment could
// tell them apart, so: a real HeadServer, a real client socket closed mid-turn, an upstream
// parked on SCENARIO:hold, and a watchdog budget so large that any slot release observed inside
// the assertion window CANNOT be the watchdog.
package splice.head

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private class CollectDisconnectAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-cd", "acct-cd")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerCollectDisconnectTest {

    private val mock = MockChatGptUpstream()
    private val port: Int get() = head.port
    private lateinit var head: HeadServer
    private val gate = InflightGate({ 0 })
    private lateinit var tmp: java.nio.file.Path

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) = runBlocking {
        tmp = tempDir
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
                    auth = CollectDisconnectAuth(),
                    locations = ProviderLocations(baseUrl = mock.baseUrl),
                    // Deliberately enormous: the watchdog must never be the thing that frees the
                    // slot inside this test's window, or the experiment answers nothing.
                    watchdog = WatchdogBudget(600.seconds, 600.seconds, 900.seconds),
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(
                    totalTimeoutMs = 900_000,
                ),
                gate = gate,
                log = {},
            ),
        )
        head.start()
        awaitListening(port)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        mock.releaseHold() // never leave a parked upstream thread behind
        head.stop()
        mock.stop()
    }

    /** Write the request head + body on a raw socket: a real client whose close() is a real FIN,
     *  with no HTTP-client connection pool or cancellation semantics in between. The two arms
     *  differ in exactly one byte-range — `stream` — so any difference in outcome is the path. */
    private fun openTurn(
        stream: Boolean,
        scenario: String = "hold",
        session: Boolean = true,
        sessionId: String = "synthetic-collect-$stream-$scenario",
    ): Socket {
        val body = """{"model":"claude-codex--gpt-5.6-sol","stream":$stream,"max_tokens":64,""" +
            """"system":"You are a test. SCENARIO:$scenario",""" +
            """"messages":[{"role":"user","content":"go"}]}"""
        val socket = Socket("127.0.0.1", port)
        val request = "POST /v1/messages HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Authorization: Bearer test-inference-token\r\n" +
            (if (session) "x-claude-code-session-id: $sessionId\r\n" else "") +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "Connection: close\r\n\r\n" + body
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().flush()
        return socket
    }

    // A deadline poll, the rule's sanctioned shape: gate and mock state change server-side after the
    // client's hang-up, and neither offers a signal to await.
    private suspend fun waitFor(capMs: Long, cond: () -> Boolean): Boolean {
        val pollMs = 50L
        val deadline = System.currentTimeMillis() + capMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            delay(pollMs)
        }
        return cond()
    }

    /** Drive one turn to the parked-upstream state and hang the client up there. Returns whether
     *  the gate slot came back within [observeMs] — the whole experiment in one number. */
    private suspend fun abandonMidTurnAndPoll(stream: Boolean, observeMs: Long, session: Boolean = true): Boolean {
        mock.resetHold()
        val upstreamBefore = mock.upstreamBodies.size
        val socket = openTurn(stream, session = session)
        // Mid-turn means mid-turn: the slot is held AND the upstream leg is open and parked on the
        // hold latch. Asserting on the slot alone would also pass for a request that never reached
        // upstream at all.
        assertTrue(waitFor(15_000) { gate.snapshot().inflight == 1 }, "the turn must hold a gate slot")
        assertTrue(
            waitFor(15_000) { mock.upstreamBodies.size > upstreamBefore },
            "the turn must have reached upstream before the client hangs up",
        )
        socket.close()
        val freed = waitFor(observeMs) { gate.snapshot().inflight == 0 }
        // The hold latch is still armed, so nothing here can be a turn that simply FINISHED.
        assertEquals(1L, mock.holdRelease.count, "the upstream must still be parked for this to mean anything")
        mock.releaseHold()
        // Whatever the outcome, leave the gate empty for the next arm.
        assertTrue(waitFor(30_000) { gate.snapshot().inflight == 0 }, "the released turn must drain")
        assertTrue(AsyncFileIo.drain())
        val row = rowOf(if (session) "synthetic-collect-$stream-hold" else null)
        assertEquals(OutcomeTag.CLIENT_ABORT.wire, row["outcome"]?.jsonPrimitive?.content)
        return freed
    }

    /** The one perf row of [session]'s turn; null picks the one turn this class sends with no session. */
    private fun rowOf(session: String?) = Files.readAllLines(tmp.resolve("perf.jsonl"))
        .map { Json.parseToJsonElement(it).jsonObject }
        .single { it["session_id"]?.jsonPrimitive?.contentOrNull == session }

    /** CONTROL ARM — proves the instrument. A stream whose first model frame arrived watches
     *  Netty's closeFuture as well as its keepalive pinger, so either can return the slot promptly.
     *  A failure here means the raw-socket hang-up is not observable. */
    @Test
    fun `a stream-true turn abandoned mid-hold gets its gate slot back promptly`() = runBlocking {
        assertTrue(
            abandonMidTurnAndPoll(stream = true, observeMs = 20_000),
            "the stream path must free its slot on a client hang-up: ${gate.snapshot()}",
        )
    }

    /** A client that hangs up mid-stream is not an answer to continue: the gateway asks the provider ONCE and stops.
     *  The re-anchor gate reads the client as gone and vetoes a continuation; this pins that end to end, because a
     *  continuation is a second upstream round nobody is reading — the shape of the connection HeadServerLoadTest
     *  found still parked after every client was cancelled (Nov 13, 2026). The provider is still parked on the hold
     *  latch, so a second round would block inside it and be recorded here. */
    @Test
    fun `a client hang-up mid-stream asks upstream once and stops`() = runBlocking {
        mock.resetHold()
        val before = mock.upstreamBodies.size
        val socket = openTurn(stream = true, sessionId = "synthetic-once-stream-hold")
        try {
            assertTrue(waitFor(15_000) { gate.snapshot().inflight == 1 }, "the turn must hold a gate slot")
            assertTrue(waitFor(15_000) { mock.upstreamBodies.size > before }, "the turn must reach upstream")
            // The delta is on the wire before the client goes, so the head has content it could salvage.
            socket.soTimeout = 15_000
            val reader = socket.getInputStream().bufferedReader()
            var sawDelta = false
            while (!sawDelta) {
                val line = reader.readLine() ?: break
                sawDelta = line.contains("\"delta\"")
            }
            assertTrue(sawDelta, "the first delta must reach the client before it hangs up")
            socket.close()
            assertTrue(
                waitFor(20_000) { gate.snapshot().inflight == 0 },
                "the hang-up must free the slot: ${gate.snapshot()}",
            )
            // A proof of absence: nothing signals "no second POST", so a bounded window is the instrument.
            waitFor(3_000) { mock.upstreamBodies.size > before + 1 }
            assertEquals(
                before + 1,
                mock.upstreamBodies.size,
                "a client that hung up made the gateway ask upstream again: ${mock.upstreamBodies.map { it.first }}",
            )
            assertEquals(1L, mock.holdRelease.count, "the upstream must still be parked for this to mean anything")
        } finally {
            socket.close()
            mock.releaseHold()
            assertTrue(waitFor(30_000) { gate.snapshot().inflight == 0 }, "the released turn must drain")
            assertTrue(AsyncFileIo.drain())
        }
    }

    @Test
    fun `stream client hangup before first model frame releases admission promptly`() = runBlocking {
        mock.resetStartHold()
        val before = mock.upstreamBodies.size
        val socket = openTurn(stream = true, scenario = "holdstart")
        val freed = try {
            assertTrue(waitFor(15_000) { gate.snapshot().inflight == 1 })
            assertTrue(waitFor(15_000) { mock.upstreamBodies.size > before })
            socket.close()
            val released = waitFor(8_000) { gate.snapshot().inflight == 0 }
            assertEquals(1L, mock.startHoldRelease.count, "the backend must still be held before its first item")
            released
        } finally {
            socket.close()
            mock.startHoldRelease.countDown()
        }
        assertTrue(waitFor(30_000) { gate.snapshot().inflight == 0 })
        assertTrue(freed, "a pre-header hangup must not retain admission until the 120s status hold")
    }

    /** INVERTED (HD-29). Same socket, same close(), same parked upstream as the control arm: collect observes
     *  hang-up via Netty closeFuture → ClientChannel.connectionClosed, so the slot comes back without a pinger and
     *  without waiting for the 600s watchdog. Since 2026-11-09 that holds for a collect with no session only: one with a
     *  session is held for its re-send (the next test), and a turn with no session cannot be tied to one. */
    @Test
    fun `a stream-false turn with no session abandoned mid-collect gets its slot back via connection-closed`() =
        runBlocking {
            assertTrue(
                abandonMidTurnAndPoll(stream = false, observeMs = 20_000, session = false),
                "a collect with no session must free its slot on a client hang-up: ${gate.snapshot()}",
            )
            assertTrue(AsyncFileIo.drain())
            assertTrue(PerfKeys.ARRIVAL_TO_FIRST_CLIENT_BYTE_MS !in rowOf(null), "an abandoned collect sent no reply")
        }

    /** Rewritten 2026-11-09 (it asserted the cancel above for every collect): Claude Code hangs up a stream:false
     *  request at about 360 s and sends it again, and cancelling it threw five minutes of upstream work away per
     *  send, 228 times for one subagent on Nov 8-9. A collect with a session now runs on detached on its own slot,
     *  so the re-send can follow it (CollectCompactionRetryTest), and the slot comes back when the upstream ends. */
    @Test
    fun `a stream-false turn abandoned mid-collect runs on detached on its slot until the upstream ends`() =
        runBlocking {
            mock.resetHold()
            val upstreamBefore = mock.upstreamBodies.size
            val socket = openTurn(stream = false)
            assertTrue(waitFor(15_000) { gate.snapshot().inflight == 1 }, "the turn must hold a gate slot")
            assertTrue(waitFor(15_000) { mock.upstreamBodies.size > upstreamBefore }, "the turn must reach upstream")
            socket.close()
            // Long enough for the connection-closed path above to have freed the slot, had it cancelled the turn.
            val freedEarly = waitFor(3_000) { gate.snapshot().inflight == 0 }
            assertTrue(!freedEarly, "a held collect keeps its slot while its upstream runs: ${gate.snapshot()}")
            assertEquals(1L, mock.holdRelease.count, "the upstream must still be parked")
            mock.releaseHold()
            assertTrue(waitFor(30_000) { gate.snapshot().inflight == 0 }, "the slot comes back when the upstream ends")
        }
}
