package splice.app.peer.owner

import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.owner.PeerOwnerProcesses
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker

// why: periodic liveness probe catches zombie or orphaned helper processes even when onExit() has not fired yet.
private const val OWNER_WATCH_POLL_MS = 2_000L

/** The helper owns this cancellable process-exit wait; a daemon restart has no bearing on it. */
internal class PeerOwnerWatch(
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val pollIntervalMs: Long = OWNER_WATCH_POLL_MS,
) {
    suspend fun await(owner: NativeProcess) {
        val process = ProcessHandle.of(owner.pid).orElse(null) ?: return
        val exit = process.onExit()
        while (processes.live(owner)) {
            if (exit.isDone) return
            val done = withTimeoutOrNull(pollIntervalMs) {
                exit.await()
                true
            }
            if (done == true) return
        }
    }

    /** Periodically sweeps dead, zombie, orphaned, and gone-seat peers until the ticker stops. */
    suspend fun sweepLoop(retirement: PeerOwnerRetirement, ticker: Ticker = ProcessTicker()) {
        retirement.sweep()
        while (ticker.awaitTick(pollIntervalMs)) retirement.sweep()
    }
}
