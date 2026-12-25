package splice.app.control.wake

import splice.app.control.SessionHeadPooled
import splice.app.control.SessionTurnEnded
import splice.core.failure.SessionNote
import splice.core.perf.OutcomeTag
import splice.core.util.WallClock
import splice.sessions.http.SessionEnding
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute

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

// why: a wake is written down only once seatd has answered, some seconds after it was found due.
private const val NEAR_RESET_MS = NEXT_WINDOW_MS + RESET_MARGIN_MS

/** The endings of a request row that say a plan limit ended the turn. */
private val LIMIT_ENDINGS = setOf(OutcomeTag.PLAN_LIMIT.wire, OutcomeTag.ALL_ACCOUNTS_EXHAUSTED.wire)

/** Claude Code's word for a session that shows its person a question or a permission prompt. */
private const val AT_A_DIALOG = "waiting"

/** One stopped session as it reads now: its registration, how its last request ended, and how its conversation does. */
internal data class StoppedSession(
    val record: SessionRecord,
    val ending: SessionEnding,
    val conversation: ConversationEnd?,
    /** splice's own request row tells of the stop, and not the conversation alone. */
    val rowed: Boolean = true,
) {
    val id: String get() = record.sessionId.orEmpty()
    val stop: LimitStop? get() = conversation?.stop

    val cutByRestart: Boolean get() = ending.outcome == OutcomeTag.RESTARTED.wire

    /** Whether a plan limit ended the turn, so that a login with room for it ends the wait too. */
    val limited: Boolean get() = ending.outcome in LIMIT_ENDINGS

    /** Whether the session still runs where it was stopped. One reopened past splice is on a plan of its own, and
     *  splice's older row says nothing about that one. */
    val onItsPlan: Boolean
        get() = record.head?.let { it == ending.head } ?: (!rowed || record.route is SessionRoute.Door)

    /** Whether the turn ended on something a wake can follow. */
    val waits: Boolean
        get() = ending.outcome in WAITING_ENDINGS || ending.outcome in WAITING_FOR_A_TIME && until != null

    /** When the ending said that the session can go on. */
    val until: Long? get() = ending.resumeAtMs ?: ending.resetMs

    /** The wakes splice sent before `sessionWake` existed, which "list" leaves as they were: a login joined, a turn
     *  held across a restart can be tried again, or the reset that splice's own row stated has passed. */
    fun standingWake(note: SessionNote): Boolean = when (note) {
        SessionNote.NEW_LOGIN, SessionNote.RETRY -> true
        SessionNote.RESET -> rowed
        SessionNote.FREED -> false
    }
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
        val waitsHere = session.ending.head == head && session.onItsPlan
        return waitsHere && session.ending.atMs > actedAt && session.waits && over(session, note)
    }

    /** A new login ends the wait at once. A head that serves again may do so long before the stated reset, by another
     *  login, but right after that reset it is no better proof than the reset itself. Shortly before it the session
     *  waits too: a wake refused then would use up that reset as well, for want of [NEXT_WINDOW_MS] between them. */
    fun over(session: StoppedSession, note: SessionNote): Boolean = when (note) {
        SessionNote.NEW_LOGIN -> true
        SessionNote.FREED -> session.until?.let { clock() - it in -NEAR_RESET_MS until RESET_MARGIN_MS } != true
        SessionNote.RESET, SessionNote.RETRY -> session.ending.wakeAtMs(RESET_MARGIN_MS)?.let { it <= clock() } == true
    }

    fun held(session: StoppedSession, note: SessionNote, head: String): String? = when {
        retryOwns(session.record, note, head) -> "its own retry"
        !endsAtError(session, note) -> "itself, because its conversation does not end at a limit"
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
        // each such ending is a turn that waited, and not a refusal that a wake ran into
        ask.note == SessionNote.NEW_LOGIN || session.cutByRestart -> session.ending.atMs > last.atMs
        // a clock set back since the stop puts the wake before the answers the session gave earlier
        else -> answeredSince(session, maxOf(last.atMs, last.stoppedAtMs)) || resetSince(session.ending, last.atMs)
    }

    /** Why the stop is too old to be woken for, or null. Its limit was over at the reset it stated, or, where it stated
     *  none, at the stop itself, unless the plan was still seen refusing at [heldAtMs]. A wait that only a new login
     *  ends is never too old when one joins. */
    fun tooOld(session: StoppedSession, note: SessionNote, heldAtMs: Long?): String? {
        val until = session.until
        val overAt = maxOf(until ?: session.ending.atMs, heldAtMs ?: 0L)
        return when {
            until == null && note == SessionNote.NEW_LOGIN || clock() - overAt <= TOO_OLD_MS -> null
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
    private fun endsAtError(session: StoppedSession, note: SessionNote): Boolean =
        session.stop != null || session.record.status.state in IN_ITS_RETRY || rowSuffices(session, note)

    /** For the wakes splice always sent, its own row is enough where the conversation cannot say: `transcriptView` is
     *  off, or the client met a restart, and ends on whatever error it found when it gave up. */
    private fun rowSuffices(session: StoppedSession, note: SessionNote): Boolean =
        session.standingWake(note) && (session.conversation == null || session.cutByRestart)

    private fun asksPerson(session: StoppedSession): Boolean {
        val status = session.record.status
        return status.waitingFor != null || status.state == AT_A_DIALOG || session.stop?.asksPerson == true
    }

    private fun retryOwns(record: SessionRecord, note: SessionNote, head: String): Boolean =
        record.status.state in IN_ITS_RETRY && retryAtHead(note, head)

    private fun retryAtHead(note: SessionNote, head: String): Boolean =
        note != SessionNote.NEW_LOGIN || pooled.pooled(head)
}
