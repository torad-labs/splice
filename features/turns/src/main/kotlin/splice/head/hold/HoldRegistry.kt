// NEW: failure-handling slice 5 (2026-10-27). A head's held turns, by the login each waits on (final-design.md section
// 9, "What wakes it, whichever comes first"). One probe schedule per login: the earliest eligible turn probes, and the
// others wait for its answer, so ten turns held on one spent window send one probe, not ten. A probe served, another
// turn's answer on the login, a quota reading turned allowed, a login joining the head and the console's try-now each
// wake the held turns before their timer.
//
// Nov 13, 2026: a login that joins reaches the turns that are waiting, and a turn is not waiting between its refusal
// and its place here: it has asked which login can take it, been told none, and written its line. A login that joined
// in that moment signalled no one, and the turn then waited out its whole limit beside a login that could serve it.
// The registry counts the joins, a turn carries the count it last heard, and a turn that takes its place behind the
// count is told at once ([HoldRegistry.join]).
package splice.head.hold

import kotlinx.coroutines.Deferred
import splice.core.failure.FailureCause
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldWake
import splice.upstream.retry.HoldWakes
import splice.upstream.retry.LoginProbeClock
import splice.upstream.retry.ProbeSchedule
import splice.upstream.retry.Probes

/** The held turns of one head, and the signals that wake them. */
public class HoldRegistry : HoldWakes, LoginProbeClock {
    /** One login's held turns, oldest first, and its one probe schedule: [probes] sent so far, the last at [lastProbeMs]
     *  on the wall clock. */
    private class LoginHolds {
        val turns = mutableListOf<HeldTurn>()
        var probes = 0
        var lastProbeMs: Long? = null
        var inFlight: HeldTurn? = null
        var next: Pair<HeldTurn, Long>? = null
            private set

        fun elect() {
            val previous = next
            next = if (inFlight == null) {
                turns.asSequence().filter { it.waiting }.mapNotNull { turn ->
                    deadline(turn.ask)?.let { turn to it }
                }.minByOrNull { it.second }
            } else {
                null
            }
            if (previous != next) {
                previous?.first?.changed()
                next?.first?.changed()
            }
        }

        private fun deadline(ask: HoldAsk): Long? {
            if (ask.probes == Probes.NONE) return null
            val at = (lastProbeMs ?: ask.heldSinceMs) + ProbeSchedule.gapMs(ask.probes, probes)
            val reset = ask.until?.toEpochMilli()
            return at.takeIf { reset == null || at < reset }
        }
    }

    private val lock = Any()
    private val byLogin = LinkedHashMap<String, LoginHolds>()
    private var joined = 0L

    /** How many times a login has joined the head. */
    private var logins = 0L

    override fun wake(wake: HoldWake) {
        when (wake) {
            is HoldWake.Served -> served(wake.login)
            HoldWake.Allowed -> allowed()
            HoldWake.Joined -> joined()
            is HoldWake.TryNow -> tryNow(wake.login)
        }
    }

    /** The console's try-now: the turn waiting longest on [login], or on every login when null, sends at once, past
     *  any turn of the login that is already sending: a person asked, and that one's answer may be minutes away.
     *  Answers how many logins were probed. */
    public fun tryNow(login: String? = null): Int = synchronized(lock) {
        byLogin.filterKeys { login == null || it == login }.values
            .mapNotNull { holds -> holds.turns.firstOrNull { it.waiting } }
            .count { it.signal(HoldWake.TryNow(login)) }
    }

    /** A quota reading turned allowed: every login whose turns hold on a limit probes at once, unless its oldest turn
     *  is sending already, whose answer the others wait for. */
    public fun allowed() {
        synchronized(lock) {
            byLogin.values.forEach { holds ->
                holds.turns.firstOrNull()?.takeIf { it.ask.cause is FailureCause.Provider.Limited }
                    ?.signal(HoldWake.Allowed)
            }
        }
    }

    /** A login joined the head: every held turn that it, or another login, can serve moves there, and the rest go on
     *  waiting. Answers how many turns were waiting to hear it. */
    public fun joined(): Int = synchronized(lock) {
        logins++
        byLogin.values.flatMap { it.turns }.count { turn ->
            turn.signal(HoldWake.Joined).also { heard -> if (heard) turn.loginsHeard = logins }
        }
    }

    /** How many times a login has joined the head so far: where a new turn starts counting from. */
    internal val loginsJoined: Long get() = synchronized(lock) { logins }

    /** A request on [login] was answered 2xx: the turns sending on it are no longer held, and the ones still waiting go
     *  on, a second apart. */
    internal fun served(login: String) {
        synchronized(lock) {
            val holds = byLogin[login] ?: return
            holds.turns.removeAll { !it.waiting }
            holds.inFlight = null
            holds.turns.forEach { it.signal(HoldWake.Served(login)) }
            holds.elect()
            if (holds.turns.isEmpty()) byLogin.remove(login)
        }
    }

    /** [turn] is held on its login: it joins the login's turns, keeping its place if it was held there before. */
    internal fun join(turn: HeldTurn, ask: HoldAsk) {
        synchronized(lock) {
            val holds = byLogin.getOrPut(turn.login) { LoginHolds() }
            // Arm before publication: a login can join or be served on another thread immediately after this lock.
            if (holds.inFlight === turn) holds.inFlight = null
            turn.arm(ask)
            if (turn !in holds.turns) {
                turn.joinedAs = joined++
                holds.turns += turn
                holds.turns.sortWith(compareBy<HeldTurn>({ it.ask.heldSinceMs }, { it.joinedAs }))
                holds.turns.filter { it !== turn }.forEach(HeldTurn::changed)
            }
            holds.elect()
            // A login that joined while the turn was on its way here signalled no one: the turn was not waiting yet.
            // It is told now, and decides as a waiting turn does.
            if (turn.loginsHeard != logins) {
                turn.loginsHeard = logins
                turn.signal(HoldWake.Joined)
            }
        }
    }

    /** [turn] ended, or moved to another login: it leaves its login's turns. */
    internal fun leave(turn: HeldTurn) {
        synchronized(lock) {
            val holds = byLogin[turn.login] ?: return
            if (!holds.turns.remove(turn)) return
            if (holds.inFlight === turn) holds.inFlight = null
            holds.elect()
            holds.turns.forEach(HeldTurn::changed)
            if (holds.turns.isEmpty()) byLogin.remove(turn.login)
        }
    }

    /** How many turns are held on [turn]'s login ahead of it: 0 for the one held longest. */
    internal fun rank(turn: HeldTurn): Int = synchronized(lock) {
        byLogin[turn.login]?.turns?.indexOf(turn)?.coerceAtLeast(0) ?: 0
    }

    override fun lastSendMs(login: String): Long? = synchronized(lock) { byLogin[login]?.lastProbeMs }

    /** One timer per login, owned by the earliest eligible turn (oldest first for ties). */
    internal fun nextProbeMs(turn: HeldTurn): Long? = synchronized(lock) {
        byLogin[turn.login]?.next?.takeIf { it.first === turn }?.second
    }

    /** Recheck the election under the same lock as join/leave; a stale timer cannot start a second send. */
    internal fun claimProbe(turn: HeldTurn, nowMs: Long): Boolean = synchronized(lock) {
        val holds = byLogin[turn.login] ?: return false
        val next = holds.next ?: return false
        if (next.first !== turn || next.second > nowMs) return false
        holds.inFlight = turn
        holds.probes++
        holds.lastProbeMs = nowMs
        holds.elect()
        true
    }

    /** [turn] sends on its login at [nowMs] for its reset or a wake: the login's next probe counts from that send, so a
     *  send at one reset is not followed at once by a probe the first hold's start scheduled. */
    internal fun sent(turn: HeldTurn, nowMs: Long) {
        synchronized(lock) {
            val holds = byLogin[turn.login] ?: return
            holds.lastProbeMs = nowMs
            holds.elect()
        }
    }

    /** A wake waiting for [turn]: completed by the next signal sent to it. */
    internal fun waitFor(turn: HeldTurn): Deferred<Unit> = synchronized(lock) { turn.wakeSignal() }

    /** The wake and the fresh wait are exchanged atomically with the publishers above. */
    internal fun takeSignal(turn: HeldTurn): HeldTurn.Signal = synchronized(lock) { turn.takeSignal() }
}
