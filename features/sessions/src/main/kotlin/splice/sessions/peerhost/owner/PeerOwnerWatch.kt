package splice.sessions.peerhost.owner

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

// why: the owner is a process this host did not start, so the kernel tells it nothing when it ends: onExit() of a
// non-child is the JDK looking too, and a zombie or orphan never fires it. Only this look sees those; seatd's events
// cannot stand in, since an owner need not be a seat. One cheap /proc read per owner every 2 s.
private const val OWNER_WATCH_POLL_MS = 2_000L

/** The helper owns this cancellable process-exit wait; a daemon restart has no bearing on it. */
internal class PeerOwnerWatch(
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val pollIntervalMs: Long = OWNER_WATCH_POLL_MS,
) {
    public suspend fun await(owner: NativeProcess) {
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
}
