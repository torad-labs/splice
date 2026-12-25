package splice.app.control.wake

import splice.core.perf.OutcomeTag
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingOf
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource

/** What a note calls the plan behind a limit that no request of splice's met. */
private const val GEMINI = "Gemini"
private const val OTHER_PLAN = "Your plan"

// why: the client writes its error a moment after splice's row; a limit this much newer than the row is another one.
private const val SAME_STOP_MS = 120_000L

/** Whether a login of the head that ended this session's request can take it up now. */
internal fun interface HeadServes {
    fun serves(session: String, ending: SessionEnding): Boolean
}

/** One look at the live sessions: the [all] that are stopped, and the [freed] among them. */
internal data class StoppedNow(val all: List<StoppedSession>, val freed: List<StoppedSession>)

/** The live sessions and the ending that holds each one back: splice's own request row, else the limit its
 *  conversation ends on, which is the only record of a client that sends its requests past splice. */
internal class StoppedSessions(
    private val sessions: SessionSource,
    private val endingOf: SessionEndingOf,
    private val conversation: ConversationEnds,
    private val heads: HeadServes,
) {
    fun all(): List<StoppedSession> = live().mapNotNull { stopped(it, conversation.read(it)) }

    fun of(session: String): StoppedSession? =
        live().firstOrNull { it.sessionId == session }?.let { stopped(it, conversation.read(it)) }

    /** Every stopped session, and those among them whose limit is over before its stated reset. A head answers for its
     *  own logins. Gemini's logins are not splice's, so there the proof is an answer the same model gave another
     *  session after the stop. */
    fun look(): StoppedNow {
        val ends = live().map { it to conversation.read(it) }
        conversation.keepOnly(ends.mapNotNullTo(HashSet()) { (record, _) -> record.sessionId })
        val answers = ends.mapNotNull { (_, end) -> end?.answered }
        val all = ends.mapNotNull { (record, end) -> stopped(record, end) }
        return StoppedNow(all, all.filter { it.limited && freed(it, answers) })
    }

    private fun freed(session: StoppedSession, answers: List<Answered>): Boolean =
        if (session.ending.head == GEMINI) {
            answers.any { it.model == session.stop?.model && it.atMs > session.ending.atMs }
        } else {
            heads.serves(session.record.sessionId.orEmpty(), session.ending)
        }

    private fun live(): List<SessionRecord> =
        sessions.read().filter { it.availability != SessionAvailability.GONE && it.sessionId != null }

    private fun stopped(record: SessionRecord, end: ConversationEnd?): StoppedSession? {
        val row = record.sessionId?.let(endingOf::endingOf)
        val said = end?.stop?.takeIf { row == null || it.atMs - row.atMs > SAME_STOP_MS }
        return (said?.let(::ending) ?: row)?.let { StoppedSession(record, it, end) }
    }

    private fun ending(stop: LimitStop): SessionEnding = SessionEnding(
        OutcomeTag.PLAN_LIMIT.wire,
        account = null,
        resetMs = stop.words.resetMs,
        atMs = stop.atMs,
        head = if (stop.gemini) GEMINI else OTHER_PLAN,
    )
}

/** How a live session's conversation ends; null when it cannot be read. */
internal interface ConversationEnds {
    fun read(record: SessionRecord): ConversationEnd?

    /** Drops what was kept for sessions that are gone. */
    fun keepOnly(sessions: Set<String>)
}
