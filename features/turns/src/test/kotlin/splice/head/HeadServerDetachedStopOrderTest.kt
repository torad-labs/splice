// NEW (V4-108): the BEHAVIOURAL half of the shutdown-order fix that the source-order observer
// (DaemonStopOrderTest, in :app) can only read, not run. It drives the REAL production path, not a
// mirror of the policy:
//
//   a restart does not wait for a detached compaction. A compaction whose client hung up outlives its
//   client (5f3df5cb), and its handed-off slot travels with the drive. Since Oct 29, 2026 the stop's drain is
//   0 (the new daemon just takes over), so stopDetached ends it at once and releases its
//   slot, and the next daemon is not held. A console restart still waits for compactions first
//   (RestartAfterCompactions); `splice restart --now` does not.
//
// That a compaction after the restart can still detach is HeadServerCompactionReplayTest's.
package splice.head

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

// why 50ms: the precondition polls (a slot held, a detach logged) flip at human speed; a 50ms
// interval keeps a 20s deadline from busy-spinning while still catching a quick flip promptly.
// why 10s: ending the compaction and stopping the engine take a few seconds at most; the old drain held the next
// daemon for up to 45s.
private const val TAKEOVER_BOUND_MS = 10_000L

private const val POLL_INTERVAL_MS = 50L

private class DetachedStopOrderAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-dso", "acct-dso")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

class HeadServerDetachedStopOrderTest {
    private fun provider(mock: MockChatGptUpstream): TestResponsesProvider =
        TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "claudex"),
                catalog = solCatalog(),
                pinnedModel = "gpt-5.6-sol",
                auth = DetachedStopOrderAuth(),
                locations = ProviderLocations(baseUrl = mock.baseUrl),
                // Enormous on purpose: nothing in these tests may end the turn but the hold release.
                watchdog = WatchdogBudget(600.seconds, 600.seconds, 900.seconds),
                loginCommand = "claudex login",
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        )

    private fun deps(
        tmp: Path,
        gate: InflightGate,
        lines: CopyOnWriteArrayList<String>,
    ): HeadDeps = headDeps(
        tmp = tmp,
        upstream = UpstreamClient(totalTimeoutMs = 900_000),
        gate = gate,
        log = { lines += it },
        // Each drain poll yields a beat, so the detached drive's slot release can run between polls.
        seams = HeadDeps.HeadSeams(waiter = Waiter { yield() }),
    )

    private suspend fun waitFor(capMs: Long, cond: () -> Boolean): Boolean = pollUntil(capMs, POLL_INTERVAL_MS, cond)

    /** Opens a compaction, holds its slot, then hangs up the client so the drive detaches. */
    private suspend fun openDetachedCompaction(
        mock: MockChatGptUpstream,
        gate: InflightGate,
        lines: CopyOnWriteArrayList<String>,
        port: Int,
    ) {
        val upstreamBefore = mock.upstreamBodies.size
        val socket = openTurn(port, "sess-compaction", HELD_COMPACTION)
        assertTrue(
            waitFor(20_000) { mock.upstreamBodies.size > upstreamBefore },
            "precondition: the compaction must reach upstream before the client hangs up",
        )
        assertTrue(waitFor(20_000) { gate.snapshot().inflight == 1 }, "precondition: the compaction holds a slot")
        socket.close() // the client hangs up mid-lull; the drive detaches
        assertTrue(
            waitFor(20_000) { lines.any { it.contains("continues detached") } },
            "precondition: the compaction must detach: ${lines.joinToString("")}",
        )
    }

    @Test
    fun `a restart ends a detached compaction at once instead of waiting for it`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val mock = MockChatGptUpstream()
        val gate = InflightGate({ 4 }, { 4 })
        val lines = CopyOnWriteArrayList<String>()
        val head = HeadServer(
            provider = provider(mock),
            listenPort = 0,
            deps = deps(tmp, gate, lines),
        )
        try {
            mock.resetHold()
            head.start()
            val port = head.port
            awaitListening(port)
            openDetachedCompaction(mock, gate, lines, port)
            assertTrue(gate.snapshot().inflight == 1, "the slot travels with the detached drive")

            // The upstream stays held for the whole stop: nothing the compaction does may hold the next daemon.
            val began = System.nanoTime()
            head.stop()
            val stoppedMs = (System.nanoTime() - began) / 1_000_000

            assertTrue(stoppedMs < TAKEOVER_BOUND_MS, "the stop waited $stoppedMs ms on a detached compaction")
            assertTrue(gate.snapshot().inflight == 0, "the ended compaction must release its slot")
        } finally {
            mock.releaseHold() // never leave a parked upstream thread behind
            head.stop()
            mock.stop()
        }
    }
}
