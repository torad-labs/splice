// NEW: V4-125 — the LIVENESS half of the idle tier (law: IDLE IS A PROBE, NEVER AN ERROR).
//
// The defect this closes: the SSE path passed NO path pulse, so [TurnWatchdog.launchIn] read its
// NEVER_PINGED_MS default and every SSE round past its tier was reaped BY CONSTRUCTION. The tier was
// a verdict served on a transport that had no way to answer it, which is how a silent-but-alive
// backend — a model reasoning, a prefill still running — became a client-visible error.
//
// Two facts are pinned here:
//
//   1. A LIVE PATH HOLDS. The round is polled on, never reaped by its tier, and the hold RECORDS WHAT PROVED IT:
//      "last server ping" is a false statement on a transport that has no heartbeat.
//   2. THE PROVIDER PROBE DECIDES WHERE THE SOCKET CANNOT, and only a definite refusal ends the round. A probe that
//      could not get an answer holds it.
//
// Every idle tier asks the path the same way, the stall re-anchor tier included, so the pre-output tier stands for them
// here. What ends a held round, the whole-turn cap at the session's wall, is WatchdogTest's.
//
// CLOCK POLICY: real clock and real sleeps, on budgets short enough that each arm takes well under a second. The gate
// and the watchdog can also share one injected clock, as WatchdogTest's idle arms do.
package splice.upstream.retry

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.WatchdogBudget
import splice.upstream.ClientFrameEmitted
import splice.upstream.PathEvidence
import splice.upstream.PathLiveness
import splice.upstream.ProviderProbe
import splice.upstream.WsPathPulse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Long enough for several polls of a 300ms tier to have landed, and far below any budget here. */
private const val POLL_MS = 10L

class WatchdogLivenessTest {

    private fun budget(firstByteMs: Long, idleMs: Long, capMs: Long, stallMs: Long? = null) = WatchdogBudget(
        firstByteTimeout = firstByteMs.milliseconds,
        streamIdle = idleMs.milliseconds,
        totalCap = capMs.milliseconds,
        stallReanchor = stallMs?.milliseconds ?: Duration.INFINITE,
    )

    /** The reading SseRoundConsume supplies for EVERY SSE round: the connection is open and has not
     *  errored, so the last liveness evidence is 0ms old. Named once, because a bare `{ 0L }` at
     *  each call site reads like a rig detail when it is in fact the production reading. */
    private fun openConnection(): WsPathPulse = WsPathPulse { 0L }

    @Test
    fun `an SSE round on an open connection is held, and the hold names the connection not a ping`() {
        runBlocking {
            val slot = InflightGate({ 0 }).admittedSlot()
            val lines = mutableListOf<String>()
            val dog = TurnWatchdog(budget(firstByteMs = 300, idleMs = 300, capMs = 30_000), log = { lines += it })
            val target = launch { delay(10.seconds) }
            val poller = dog.launchIn(
                this,
                slot,
                target,
                ClientFrameEmitted { false },
                PathLiveness(
                    openConnection(),
                    PathEvidence.OPEN_CONNECTION,
                ),
            )
            withTimeout(15.seconds) { while (dog.held == null) delay(POLL_MS) }

            assertNull(dog.fired, "a round on an open connection was reaped by the tier")
            assertTrue(target.isActive, "a held round must still be running")
            val held = checkNotNull(dog.held) { "the hold must be recorded for the turn line" }
            assertEquals(PathEvidence.OPEN_CONNECTION, held.evidence, "the evidence kind must travel with the hold")
            assertEquals(300L, held.limitMs, "the sentinel names the tier's cap")
            assertFalse(held.sawClientFrame, "a handshake is not output")

            val line = lines.single()
            assertTrue("upstream connection open" in line, line)
            assertFalse(
                "server ping" in line,
                "the SSE path has no heartbeat; reporting one is the false-comment failure in a log line: $line",
            )

            poller.cancel()
            target.cancel()
            slot.release()
        }
    }

    // FACT 4, the fallback's asymmetry, and the pair is the point: the two arms below differ ONLY in
    // what the probe answers, and they must land on opposite verdicts. A probe that refuses is real
    // evidence — every connection to that provider is failing, so waiting cannot produce a token —
    // while a probe that cannot RUN (DNS, its own timeout, a provider rate-limiting the probe but not
    // the stream) is inconclusive. Collapsing the two would turn a local network hiccup into a dead
    // turn, which is the class of mistake this whole row exists to remove.
    @Test
    fun `a refusing provider probe ends a round the socket alone would have held`() =
        silentRound(ProviderProbe { false }) { dog, target ->
            val ended = withTimeoutOrNull(5.seconds) { target.join() }

            assertNotNull(ended, "a refused path must end the round rather than hold it")
            assertTrue(dog.fired is WatchdogFired.Idle, "the refusal is what the tier judged on: ${dog.fired}")
            assertNull(dog.held, "a path the provider refused must not be held")
        }

    // A probe that could not get an answer reports TRUE by contract, so this arm is indistinguishable from a reachable
    // one BY DESIGN: that is the class the row refuses to let reap. It does not throw: [ProviderProbe] answers, and the
    // production probe translates its own failures into this same answer where the specific exception types are known
    // (see UpstreamTransport.reachabilityProbe).
    @Test
    fun `a probe that cannot tell holds - only a definite refusal may reap`() =
        silentRound(ProviderProbe { true }) { dog, target ->
            withTimeout(15.seconds) { while (dog.held == null) delay(POLL_MS) }

            assertNull(dog.fired, "a probe that could not tell is not evidence of death")
            assertTrue(target.isActive, "the round must still be running")
            assertNotNull(dog.held, "an unanswered probe must fall back to holding")
        }

    /** A round silent on an open connection from its start, whose provider answers [probe]: [judged], then let go. */
    private fun silentRound(probe: ProviderProbe, judged: suspend (TurnWatchdog, Job) -> Unit) {
        runBlocking {
            val slot = InflightGate({ 0 }).admittedSlot()
            val dog = TurnWatchdog(budget(firstByteMs = 300, idleMs = 300, capMs = 30_000))
            val target = launch { delay(10.seconds) }
            val path = PathLiveness(openConnection(), PathEvidence.OPEN_CONNECTION, probe)
            val poller = dog.launchIn(this, slot, target, ClientFrameEmitted { false }, path)

            judged(dog, target)

            poller.cancel()
            target.cancel()
            slot.release()
        }
    }
}
