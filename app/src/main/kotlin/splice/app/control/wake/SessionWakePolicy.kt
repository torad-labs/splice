package splice.app.control.wake

import splice.app.control.SessionHeadPooled
import splice.app.control.SessionTurnEnded
import splice.core.failure.SessionNote
import splice.core.perf.OutcomeTag
import splice.core.util.WallClock
import splice.sessions.http.SessionEnding
import splice.sessions.registry.SessionRecord

private val IN_ITS_RETRY = setOf("working", "busy")
private val WAITING_ENDINGS = setOf(
    OutcomeTag.PLAN_LIMIT.wire,
    OutcomeTag.ALL_ACCOUNTS_EXHAUSTED.wire,
    OutcomeTag.AUTH_MISSING.wire,
)

/** The notes that say the head serves again now, whatever reset the limit named. */
private val SERVES_AGAIN = setOf(SessionNote.NEW_LOGIN, SessionNote.FREED)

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
    val limited: Boolean get() = ending.outcome in LIMIT_ENDINGS
}

/** Rechecks who owns a stopped conversation and whether its stated reset is due. */
internal class SessionWakePolicy(
    private val turnEnded: SessionTurnEnded,
    val clock: WallClock = WallClock(System::currentTimeMillis),
    private val pooled: SessionHeadPooled = SessionHeadPooled { true },
) {
    /** A door session has no head of its own: the head that ended its newest request is the one it waits for. */
    fun ready(head: String, record: SessionRecord, ending: SessionEnding, note: SessionNote, actedAt: Long): Boolean {
        val waitsHere = ending.head == head && (record.head ?: head) == head
        return waitsHere && ending.atMs > actedAt && waiting(ending) && over(ending, note)
    }

    private fun over(ending: SessionEnding, note: SessionNote): Boolean =
        note in SERVES_AGAIN || (ending.resumeAtMs ?: ending.resetMs)?.let { it <= clock() } == true

    fun held(session: StoppedSession, note: SessionNote, head: String): String? = when {
        retryOwns(session.record, note, head) -> "its own retry"
        !endsAtLimit(session) -> "itself, because its conversation does not end at a limit"
        !turnEnded.untouched(session.record, session.ending.atMs) -> "the person who took it up"
        asksPerson(session) -> "the person whose answer it waits for"
        else -> null
    }

    /** Whether the limit still reads as over at [standing]. A reset or a login that joined says so by itself, unless
     *  the plan is known to refuse again: the sessions woken first may have spent the new window. */
    fun serves(session: StoppedSession, note: SessionNote, standing: HeadStanding): Boolean =
        !session.limited || when (standing) {
            HeadStanding.SERVES -> true
            HeadStanding.HELD -> false
            HeadStanding.UNKNOWN -> note != SessionNote.FREED
        }

    /** Once per stop; a send that got no answer is not done yet. A refusal that followed a wake is the same stop until
     *  the session has answered again, another login joined, a reset later than that wake has passed, or the plan was
     *  seen refusing after that stop ([refusedStop], the stop it was last seen refusing at) and serves again: a wake
     *  that only meets the limit again never loops. */
    fun unhandled(session: StoppedSession, note: SessionNote, last: WakeLine?, refusedStop: Long?): Boolean = when {
        last == null -> true
        last.stoppedAtMs == session.ending.atMs -> last.unanswered(session.ending.atMs)
        else -> another(session, note, last.atMs, refusedStop == session.ending.atMs)
    }

    private fun another(session: StoppedSession, note: SessionNote, handledAtMs: Long, refusedSince: Boolean): Boolean {
        val newer = session.ending.atMs > handledAtMs
        return when {
            !session.limited || note == SessionNote.NEW_LOGIN -> newer
            answeredSince(session, handledAtMs) -> true
            newer && refusedSince && note == SessionNote.FREED -> true
            else -> resetSince(session.ending, handledAtMs)
        }
    }

    private fun answeredSince(session: StoppedSession, handledAtMs: Long): Boolean =
        (session.stop?.answeredAtMs ?: 0L) > handledAtMs

    private fun resetSince(ending: SessionEnding, handledAtMs: Long): Boolean =
        ending.resetMs?.let { it > handledAtMs && it <= clock() } == true

    private fun waiting(ending: SessionEnding): Boolean =
        ending.resumeAtMs != null || ending.resetMs != null || ending.outcome in WAITING_ENDINGS

    /** A subagent's limit is recorded under its session's id, so a limit counts only where the session's own
     *  conversation ends on it. A client still inside its retry has not written that end yet. */
    private fun endsAtLimit(session: StoppedSession): Boolean =
        !session.limited || session.stop != null || session.record.status.state in IN_ITS_RETRY

    private fun asksPerson(session: StoppedSession): Boolean {
        val status = session.record.status
        return status.waitingFor != null || status.state == AT_A_DIALOG || session.stop?.asksPerson == true
    }

    private fun retryOwns(record: SessionRecord, note: SessionNote, head: String): Boolean =
        record.status.state in IN_ITS_RETRY && retryAtHead(note, head)

    private fun retryAtHead(note: SessionNote, head: String): Boolean =
        note != SessionNote.NEW_LOGIN || pooled.pooled(head)
}
