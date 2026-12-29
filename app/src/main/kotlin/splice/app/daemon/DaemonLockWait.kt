// NEW: the lock loser's bounded wait — what DaemonLock's header always promised ("the loser waits
// briefly, health-checks the winner, exits 0 LOUD") and Main never did: one tryLock, then exit.
//
// Why a single attempt loses to a daemon that is already leaving (fresh-machine e2e, 2026-09-02):
// `splice restart` spawns the new daemon the moment the old one's PORTS are free, and a port is
// free at unbind — but the old process releases the lock only after its engines' stop grace, the
// async log drain and lock.close(), up to a second later on a loaded box. The new JVM reached
// tryLock inside that window, printed "the winner serves", and exited — while the "winner" was
// the process on its way out. Nothing served, and restart reported "did not come up".
//
// So the loser now polls the lock for the old daemon's whole teardown floor (STOP_DEADLINE_MS +
// TEARDOWN_TAIL_GRACE_MS in Main.kt, 10s) — still inside the spawner's 15s health budget — and
// yields at once to a peer that ANSWERS /health, because that one is a live winner, not a
// leaving one. Thread.sleep, not delay: this runs before any coroutine scope exists, the same
// way the CLI's own port polls do.
package splice.app.daemon

import splice.core.util.MonoClock
import splice.daemonclient.DaemonProbe

/** Answers whether a daemon is serving on [port]; injected so the wait is testable without a socket. */
internal fun interface PeerProbe {
    fun serving(port: Int): Boolean
}

internal enum class LockOutcome { WON, PEER_SERVING, EXPIRED }

internal class DaemonLockWait(
    private val peer: PeerProbe = PeerProbe { port -> DaemonProbe.healthVersion(port) != null },
    private val polls: Int = LOCK_WAIT_POLLS,
    private val pollIntervalMs: Long = LOCK_POLL_INTERVAL_MS,
) {
    /** Poll [lock] until it is ours, a live peer answers on [controlPort], or the window expires. */
    fun acquire(lock: DaemonLock, controlPort: Int): LockOutcome {
        // By the clock, not by counting polls: a listener that never answers holds each probe for a while of its own.
        val deadline = MonoClock.nowMs() + windowMs()
        while (MonoClock.nowMs() < deadline) {
            if (lock.tryAcquire()) return LockOutcome.WON
            if (peer.serving(controlPort)) return LockOutcome.PEER_SERVING
            Thread.sleep(pollIntervalMs)
        }
        return if (lock.tryAcquire()) LockOutcome.WON else LockOutcome.EXPIRED
    }

    /** #523: the wait of a daemon whose predecessor agreed to hand over. That predecessor answers /health until
     *  its control server closes, so a live peer is no reason to yield here: the lock alone decides. The window is
     *  the same one, which covers the predecessor's whole stop ladder, asked at [HAND_OVER_POLL_MS]. */
    fun awaitHandOver(lock: DaemonLock): LockOutcome {
        val step = minOf(HAND_OVER_POLL_MS, pollIntervalMs)
        repeat((windowMs() / step).toInt()) {
            if (lock.tryAcquire()) return LockOutcome.WON
            Thread.sleep(step)
        }
        return if (lock.tryAcquire()) LockOutcome.WON else LockOutcome.EXPIRED
    }

    internal fun peerServing(controlPort: Int): Boolean = peer.serving(controlPort)

    fun windowMs(): Long = polls * pollIntervalMs
}

// 57s: the old daemon's cooperative cap plus its tail grace (Main.kt's STOP_DEADLINE_MS +
// TEARDOWN_TAIL_GRACE_MS) — past that the old process has halted and the lock is free, or the
// holder is something a new daemon must not race. Below the spawner's STARTUP_POLLS budget.
//
// V4-74 KEPT THIS DERIVATION TIED TO THE FLOOR rather than shortening it: the old daemon may be
// draining in-flight turns for up to 45s, so a new daemon that gave up on the lock sooner would
// race a process that is still serving, and the operator's restart would report "did not come up"
// while the turn it was waiting for finished fine. The spawner's budget rose with it (DaemonLaunch
// STARTUP_POLLS) so the wait still fits inside the startup it is part of.
internal const val LOCK_WAIT_POLLS = 228
internal const val LOCK_POLL_INTERVAL_MS = 250L

// why: between the retiring daemon's release of the lock and this poll's next try at it, no daemon serves, and every
// command's requests wait. At the lock loser's 250 ms that was an eighth of a second on average and a quarter at
// worst, on each restart. A try at the lock is one system call, so the hand-over asks ten times as often (#525).
internal const val HAND_OVER_POLL_MS = 25L
