// NEW: failure-handling slice 5 (2026-10-27). One turn held in its own request until its cause lifts
// (final-design.md section 9). The active client resumes automatically when a reset, probe or wake releases it.
//
// The hold opens with one line, at once, and the wire then carries a ping every 30 s (ClientChannel's heartbeat), so
// Claude Code reads a live stream. While it holds, the turn gives back its gate slot and spends none of its
// no-progress cap. It continues at the first of: its stated reset, 2 s after and a second later for each turn held
// longer on the same login; a probe the login's schedule sends; another turn's answer on the same login; a quota
// reading turned allowed; a login joining the head; the console's try-now. It ends at the session's wall, 30 s before
// the client's own timeout, at seven days, or at once when the client leaves.
//
// A HOLD FOLLOWS THE MODELS WITH ROOM (Nov 17, 2026). A turn held on a model spent on every login asks each minute
// whether another model has room, and ends as a re-send that goes on under it the minute one does: a session sat 55
// minutes behind one model's week while another had room on every login.
package splice.head.hold

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import splice.core.util.WallClock
import splice.upstream.Waiter
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.HoldWake
import splice.upstream.retry.MAX_HOLD_MS
import splice.upstream.retry.MODEL_ROOM_CHECK_MS
import splice.upstream.retry.WAKE_STAGGER_MS
import splice.upstream.retry.WAKE_STAGGER_STEP_MS

/** Lists a turn as held where the world reads it (the console's live turns), called once the turn is among its
 *  login's holds and a try-now can reach it. */
internal fun interface HoldListing {
    fun list()
}

/** One turn's place among its login's held turns, and the wait that holds it. Lives as long as the turn, so a turn
 *  held again after a probe keeps its place and its seven days. */
internal class HeldTurn(
    private val registry: HoldRegistry,
    private val waiter: Waiter,
    private val wall: WallClock,
) {
    /** The login the turn waits on. */
    var login: String = ""
        private set

    /** The current hold, published under the login registry lock. */
    private var currentAsk: HoldAsk? = null
    val ask: HoldAsk get() = checkNotNull(currentAsk)

    /** The order the registry first saw this turn in, which breaks a tie between turns held in the same millisecond. */
    var joinedAs: Long = 0L

    /** How many logins had joined the head when this turn began, or last heard of one. A turn that takes its place
     *  among the held behind the registry's count missed a join while it was not waiting. Read and written under the
     *  registry's lock, but for this first value. */
    var loginsHeard: Long = registry.loginsJoined

    /** True while the turn waits; false while it sends, so a 2xx on its login takes it off the held list. */
    @Volatile var waiting: Boolean = false
        private set

    private var woken: CompletableDeferred<Unit>? = null
    private var pending: Signal? = null

    /** A changed probe/rank recomputes the wait without sending; provider and operator wakes may resume it. */
    sealed class Signal {
        data object Changed : Signal()
        data class Wake(val wake: HoldWake) : Signal()
    }

    /** A fresh wake for the wait about to start. Called under the registry's lock. */
    fun arm(ask: HoldAsk) {
        currentAsk = ask
        arm()
    }

    private fun arm(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also {
        woken = it
        pending = null
        waiting = true
    }

    /** Wakes the wait with [wake], answering whether it was waiting. Called under the registry's lock. */
    fun signal(wake: HoldWake): Boolean {
        if (!waiting || pending is Signal.Wake) return false
        pending = Signal.Wake(wake)
        woken?.complete(Unit)
        return true
    }

    /** A predecessor left: recompute the schedule, preserving any actual wake already waiting. */
    fun changed() {
        if (!waiting || pending != null) return
        pending = Signal.Changed
        woken?.complete(Unit)
    }

    fun wakeSignal(): Deferred<Unit> = checkNotNull(woken)

    /** Consume and re-arm in the registry's critical section, so a concurrent wake cannot fall between waits. */
    fun takeSignal(): Signal {
        val signal = checkNotNull(pending)
        arm()
        return signal
    }

    /** Holds as [ask] says until the hold ends; [wallEndMs] is when the session's wall, less its margin, falls on the
     *  wall clock, and [lost] completes when the client leaves a turn that outlives it (a compaction). [listing] lists
     *  the turn as held once it is among its login's holds, which is when a try-now can reach it: listed before that,
     *  the console shows a held turn that try-now answers "nothing held". */
    suspend fun hold(
        ask: HoldAsk,
        wallEndMs: Long,
        lost: Deferred<Unit>,
        listing: HoldListing = HoldListing {},
    ): HoldEnd {
        if (login != ask.login) registry.leave(this)
        login = ask.login
        registry.join(this, ask)
        listing.list()
        try {
            return waitOut(ask, wallEndMs, lost)
        } finally {
            waiting = false
        }
    }

    private suspend fun waitOut(ask: HoldAsk, wallEndMs: Long, lost: Deferred<Unit>): HoldEnd {
        val maxAt = ask.heldSinceMs + MAX_HOLD_MS
        while (true) {
            val now = wall()
            val end = when {
                now >= wallEndMs -> HoldEnd.WALL
                now >= maxAt -> HoldEnd.MAX_HOLD
                else -> awaitWake(ask, wallEndMs, maxAt, now, lost)
            }
            if (end != null) return end
        }
    }

    private suspend fun awaitWake(
        ask: HoldAsk,
        wallEndMs: Long,
        maxAt: Long,
        now: Long,
        lost: Deferred<Unit>,
    ): HoldEnd? {
        val resetAt = ask.until?.toEpochMilli()?.let {
            it + WAKE_STAGGER_MS + registry.rank(this) * WAKE_STAGGER_STEP_MS
        }
        val probeAt = registry.nextProbeMs(this)
        val roomAt = ask.moves.model?.let { now + MODEL_ROOM_CHECK_MS }
        val next = listOfNotNull(resetAt, probeAt, roomAt, wallEndMs, maxAt).min()
        return when (race(next, lost, registry.waitFor(this))) {
            Woke.Timer -> timerEnded(ask, resetAt, probeAt)
            Woke.ClientGone -> HoldEnd.CLIENT_GONE
            Woke.Signaled -> signaled(ask, minOf(wallEndMs, maxAt), lost)
        }
    }

    /** A timer came: the reset or the login's probe sends again; otherwise the turn leaves for another model where one
     *  has room now and every login is held for its own (Nov 17, 2026). */
    private fun timerEnded(ask: HoldAsk, resetAt: Long?, probeAt: Long?): HoldEnd? {
        val at = wall()
        return when {
            resetAt != null && at >= resetAt -> resumed(at)
            probeAt != null && at >= probeAt && registry.claimProbe(this, at) -> HoldEnd.RESUME
            ask.moves.model?.invoke(ask.cause) == true -> {
                registry.leave(this)
                HoldEnd.MODEL_ROOM
            }
            else -> null
        }
    }

    private suspend fun signaled(ask: HoldAsk, boundAt: Long, lost: Deferred<Unit>): HoldEnd? {
        val signal = registry.takeSignal(this)
        return if (signal is Signal.Wake) {
            woken(signal.wake, ask, boundAt, lost).also { if (it == HoldEnd.RESUME) registry.sent(this, wall()) }
        } else {
            null
        }
    }

    /** The turn goes on at [atMs] for its reset: the login's next probe counts from this send. */
    private fun resumed(atMs: Long): HoldEnd {
        registry.sent(this, atMs)
        return HoldEnd.RESUME
    }

    /** What a wake does: a login answered, so the turn goes a second after each turn ahead of it ([staggered]); a probe
     *  asked for goes at once; a login that joined takes the turn where it can serve it. Null where it cannot: the turn
     *  goes on waiting as it was. Until Nov 12, 2026 any join ended the hold, and a turn the new login could not serve
     *  (the same model spent there too) ended on its limit, in a session that had been waiting to continue by itself. */
    private suspend fun woken(
        wake: HoldWake,
        ask: HoldAsk,
        boundAt: Long,
        lost: Deferred<Unit>,
    ): HoldEnd? = when (wake) {
        is HoldWake.Served -> staggered(boundAt, lost)
        HoldWake.Allowed, is HoldWake.TryNow -> HoldEnd.RESUME
        HoldWake.Joined -> if (ask.moves.login?.invoke(ask.cause) == false) {
            null
        } else {
            registry.leave(this)
            HoldEnd.LOGIN_JOINED
        }
    }

    /** The turn's own second after its login answered. It still holds until then, so a client that leaves ends it, and
     *  so does [boundAt], its session's wall or its seven days, whichever is sooner: null, and [waitOut] names which. */
    private suspend fun staggered(boundAt: Long, lost: Deferred<Unit>): HoldEnd? {
        val goesOnAt = wall() + (registry.rank(this) + 1) * WAKE_STAGGER_STEP_MS
        return when {
            race(minOf(goesOnAt, boundAt), lost) == Woke.ClientGone -> HoldEnd.CLIENT_GONE
            wall() >= boundAt -> null
            else -> HoldEnd.RESUME
        }
    }

    /** What ended one wait. */
    private sealed class Woke {
        data object Timer : Woke()
        data object ClientGone : Woke()
        data object Signaled : Woke()
    }

    /** The first of: the wall clock reaching [untilMs], the client leaving, a [wake] where one is listened for. What is
     *  left is read as the wait begins, so a turn that was slow to get here does not wake that much late. */
    private suspend fun race(untilMs: Long, lost: Deferred<Unit>, wake: Deferred<Unit>? = null): Woke = coroutineScope {
        val timer = async { waiter.wait((untilMs - wall()).coerceAtLeast(0L)) }
        try {
            select {
                if (wake != null) wake.onAwait { Woke.Signaled }
                timer.onAwait { Woke.Timer }
                lost.onAwait { Woke.ClientGone }
            }
        } finally {
            timer.cancel()
        }
    }
}
