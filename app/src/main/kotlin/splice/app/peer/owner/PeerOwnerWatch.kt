package splice.app.peer.owner

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.owner.PeerOwnerProcesses
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

// why: periodic liveness probe catches zombie or orphaned helper processes even when onExit() has not fired yet.
private const val OWNER_WATCH_POLL_MS = 2_000L

/** The helper owns this cancellable process-exit wait; a daemon restart has no bearing on it. */
internal class PeerOwnerWatch(
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val pollIntervalMs: Long = OWNER_WATCH_POLL_MS,
) {
    suspend fun await(owner: NativeProcess) {
        val process = ProcessHandle.of(owner.pid).orElse(null) ?: return
        if (!processes.live(owner)) return
        awaitExit(owner, process.onExit())
    }

    /** Waits for [exit] or a failed liveness check without cancelling [exit] across poll timeouts. */
    internal suspend fun awaitExit(owner: NativeProcess, exit: CompletableFuture<ProcessHandle>) {
        val exited = CompletableDeferred<Unit>()
        val pending = AtomicReference<CompletableDeferred<Unit>?>(exited)
        // A failed notification says nothing about the owner; keep polling its process identity.
        val observer = exit.thenRun { pending.getAndSet(null)?.complete(Unit) }
        try {
            while (!exited.isCompleted && processes.live(owner)) {
                withTimeoutOrNull(pollIntervalMs) { exited.await() }
            }
        } finally {
            pending.set(null)
            observer.cancel(false)
            exited.cancel()
        }
    }

    /** Periodically sweeps dead, zombie, orphaned, and gone-seat peers until the ticker stops. */
    suspend fun sweepLoop(retirement: PeerOwnerRetirement, ticker: Ticker = ProcessTicker()) {
        retirement.sweep()
        while (ticker.awaitTick(pollIntervalMs)) {
            Cancellables.runCatchingBestEffort { retirement.sweep() }.onFailure { failure ->
                HandledFailures.record("peer_owner_watch.sweep", failure)
            }
        }
    }
}
