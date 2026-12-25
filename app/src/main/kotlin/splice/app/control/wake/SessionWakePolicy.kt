package splice.app.control.wake

import splice.app.control.SessionHeadPooled
import splice.app.control.SessionTurnEnded
import splice.core.failure.SessionNote
import splice.core.perf.OutcomeTag
import splice.core.util.WallClock
import splice.sessions.http.SessionEnding
import splice.sessions.registry.SessionRecord

private val IN_ITS_RETRY = setOf("working", "busy")

/** The endings that wait for a login or for the plan. */
private val WAITING_ENDINGS = setOf(
    OutcomeTag.PLAN_LIMIT.wire,
    OutcomeTag.ALL_ACCOUNTS_EXHAUSTED.wire,
    OutcomeTag.AUTH_MISSING.wire,
)

/** The endings that wait only for a time they named: a turn that was held when splice restarted, and a rate limit whose
 *  provider stated a quota reset, which is how some name a spent plan. A failure of any other kind is no limit. It
 *  passes without splice, and a session woken into it would only meet it again. */
private val WAITING_FOR_A_TIME = setOf(OutcomeTag.RESTARTED.wire, OutcomeTag.RATE_LIMITED.wire)

// why: a provider that turns a burst away states a reset seconds or minutes ahead, again at every try. A refusal whose
// reset lies this long after the wake that met it names another window, which its session may wait for.
private const val NEXT_WINDOW_MS = 600_000L

// why: whoever left a session standing for more than a day after its limit was over has moved on, and a session opened
// again only to read it must not start working by itself.
private const val TOO_OLD_MS = 86_400_000L

// why: a provider a few seconds late, a clock a few seconds ahead, or a reset written without its seconds turns the
// first request after a reset away, and the session that made it has used up its wake.
internal const val RESET_MARGIN_MS = 60_000L

/** When a session can be told to go on by what its ending says. */
internal object WakeTime {
    /** [RESET_MARGIN_MS] after a reset the provider stated; splice's own time for its next try stands as it is. */
    fun of(ending: SessionEnding): Long? =
        ending.resetMs?.let { (ending.resumeAtMs ?: it) + RESET_MARGIN_MS } ?: ending.resumeAtMs
}

/** The endings of a request row that say a plan limit ended the turn. */
private val LIMIT_ENDINGS = setOf(OutcomeTag.PLAN_LIMIT.wire, OutcomeTag.ALL_ACCOUNTS_EXHAUSTED.wire)

/** Claude Code's word for a session that shows its person a question or a permission prompt. */
private const val AT_A_DIALOG = "waiting"

/** One stopped session as it reads now: its registration, how its last request ended, and how its conversation does. */
internal data class StoppedSession(
    val record: SessionRecord,
    val ending: SessionEnding,
    val conversation: ConversationEnd?,
) {
    val id: String get() = record.sessionId.orEmpty()
    val stop: LimitStop? get() = conversation?.stop

    /** Whether a plan limit ended the turn, so that a login with room for it ends the wait too. */
    val limited: Boolean get() = ending.outcome in LIMIT_ENDINGS

    /** Whether the turn ended on something a wake can follow. */
    val waits: Boolean
        get() = ending.outcome in WAITING_ENDINGS || ending.outcome in WAITING_FOR_A_TIME && until != null

    /** When the ending said that the session can go on. */
    val until: Long? get() = ending.resumeAtMs ?: ending.resetMs
}

/** Rechecks who owns a stopped conversation and whether its stated reset is due. */
internal class SessionWakePolicy(
    private val turnEnded: SessionTurnEnded,
    val clock: WallClock = WallClock(System::currentTimeMillis),
    private val pooled: SessionHeadPooled = SessionHeadPooled { true },
) {
    /** A door session names no head: each turn runs on the provider of the model it names, so the one its newest ending
     *  names is the one it waits on. */
    fun ready(head: String, session: StoppedSession, note: SessionNote, actedAt: Long): Boolean {
        val waitsHere = session.ending.head == head && (session.record.head ?: head) == head
        return waitsHere && session.ending.atMs > actedAt && session.waits && over(session, note)
    }

    /** A new login ends the wait at once. A head that serves again may do so long before the stated reset, by another
     *  login, but right after that reset it is no better proof than the reset itself. */
    private fun over(session: StoppedSession, note: SessionNote): Boolean = when (note) {
        SessionNote.NEW_LOGIN -> true
        SessionNote.FREED -> session.until?.let { clock() - it in 0 until RESET_MARGIN_MS } != true
        SessionNote.RESET, SessionNote.RETRY -> WakeTime.of(session.ending)?.let { it <= clock() } == true
    }

    fun held(session: StoppedSession, note: SessionNote, head: String): String? = when {
        retryOwns(session.record, note, head) -> "its own retry"
        !endsAtError(session) -> "itself, because its conversation does not end at a limit"
        !turnEnded.untouched(session.record, session.ending.atMs) -> "the person who took it up"
        asksPerson(session) -> "the person whose answer it waits for"
        else -> null
    }

    /** Whether the limit still reads as over at [standing]. A reset or a login that joined says so by itself, unless
     *  the plan is known to refuse again: the sessions woken first may have spent the new window. */
    fun serves(note: SessionNote, standing: HeadStanding): Boolean = when (standing) {
        HeadStanding.SERVES -> true
        HeadStanding.HELD -> false
        HeadStanding.UNKNOWN -> note != SessionNote.FREED
    }

    /** Once per stop, whatever ended the turn; a send that got no answer is not done yet. A refusal that followed a
     *  wake is the same stop until the session itself has answered again, another login joined, or the reset of another
     *  window ([NEXT_WINDOW_MS]) has passed. That the plan seems to serve again is never enough for a second wake: the
     *  first one was sent on the same evidence, and the refusal proved it wrong for this session's own login. */
    fun unhandled(ask: WakeAsk, session: StoppedSession, last: WakeLine?): Boolean = when {
        last == null -> true
        last.stoppedAtMs == session.ending.atMs -> last.unanswered(session.ending.atMs)
        // [ask] was sent already, and the session has stopped anew since: what let it go on then is used up
        last.stoppedAtMs == ask.stoppedAtMs -> false
        // it was not woken for that stop, so one it came to since is its first
        last.action == WakeAction.LEFT_ALONE -> session.ending.atMs > last.atMs
        ask.note == SessionNote.NEW_LOGIN -> session.ending.atMs > last.atMs
        // a clock set back since the stop puts the wake before the answers the session gave earlier
        else -> answeredSince(session, maxOf(last.atMs, last.stoppedAtMs)) || resetSince(session.ending, last.atMs)
    }

    /** Why the stop is too old to be woken for, or null. Its limit was over at the reset it stated, or, where it stated
     *  none, at the stop itself, unless the plan was still seen refusing at [heldAtMs]. A missing login ends only when
     *  one joins, so that wait is never too old. */
    fun tooOld(session: StoppedSession, heldAtMs: Long?): String? {
        val until = session.until
        val overAt = maxOf(until ?: session.ending.atMs, heldAtMs ?: 0L)
        return when {
            session.ending.outcome == OutcomeTag.AUTH_MISSING.wire || clock() - overAt <= TOO_OLD_MS -> null
            until == null -> "it stopped more than a day ago and stated no reset"
            else -> "its limit was over more than a day ago"
        }
    }

    private fun answeredSince(session: StoppedSession, handledAtMs: Long): Boolean =
        (session.stop?.answeredAtMs ?: 0L) > handledAtMs

    private fun resetSince(ending: SessionEnding, handledAtMs: Long): Boolean =
        ending.resetMs?.let { it - handledAtMs >= NEXT_WINDOW_MS && it <= clock() } == true

    /** A subagent's ending is recorded under its session's id, so it counts only where the session's own conversation
     *  ends on it. A client still inside its retry has not written that end yet. */
    private fun endsAtError(session: StoppedSession): Boolean =
        session.stop != null || session.record.status.state in IN_ITS_RETRY

    private fun asksPerson(session: StoppedSession): Boolean {
        val status = session.record.status
        return status.waitingFor != null || status.state == AT_A_DIALOG || session.stop?.asksPerson == true
    }

    private fun retryOwns(record: SessionRecord, note: SessionNote, head: String): Boolean =
        record.status.state in IN_ITS_RETRY && retryAtHead(note, head)

    private fun retryAtHead(note: SessionNote, head: String): Boolean =
        note != SessionNote.NEW_LOGIN || pooled.pooled(head)
}
