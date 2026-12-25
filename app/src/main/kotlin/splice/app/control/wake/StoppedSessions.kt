package splice.app.control.wake

import splice.core.perf.OutcomeTag
import splice.core.util.WallClock
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingOf
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource

/** What a note calls the plan behind a limit that no request of splice's met, for a session with no head of its own. */
private const val OTHER_PLAN = "Your plan"

// why: the client writes its error a moment after splice's row; a limit this much newer than the row is another one.
private const val SAME_STOP_MS = 120_000L

// why: answers that were already on their way keep arriving for a few minutes while the same model turns other sessions
// away. Only one this long after the newest refusal says that the limit is over.
private const val PROOF_AFTER_MS = 180_000L

// why: the session that was turned away may be on another login than the ones that wait, and it can stand there for days.
private const val HELD_BY_ANOTHER_MS = 1_800_000L

/** Whether the plan that stopped a session can take it up now. */
internal enum class HeadStanding {
    SERVES,

    /** Asked now, it would refuse the session again. */
    HELD,
    UNKNOWN,
}

/** What the head that ended this session's request says of its own logins; a head without a pool cannot say. */
internal fun interface HeadServes {
    fun standing(session: StoppedSession): HeadStanding
}

/** One stopped session at one look. */
internal data class StoppedNow(val session: StoppedSession, val standing: HeadStanding)

/** The live sessions and the ending that holds each one back: splice's own request row, else the limit its
 *  conversation ends on, which is the only record of a client that sends its requests past splice. */
internal class StoppedSessions(
    private val sessions: SessionSource,
    private val endingOf: SessionEndingOf,
    private val conversation: ConversationEnds,
    private val heads: HeadServes,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    private data class Read(val record: SessionRecord, val end: ConversationEnd?)

    fun all(): List<StoppedSession> = read().mapNotNull(::stopped)

    fun of(session: String): StoppedSession? =
        live().firstOrNull { it.sessionId == session }?.let { stopped(Read(it, conversation.read(it))) }

    fun look(): List<StoppedNow> {
        val now = read()
        conversation.keepOnly(now.mapNotNullTo(HashSet()) { it.record.sessionId })
        return now.mapNotNull(::stopped).map { StoppedNow(it, own(it) ?: elsewhere(it, now)) }
    }

    /** The same for one session, read again right before it is woken. */
    fun standing(session: StoppedSession): HeadStanding = own(session) ?: elsewhere(session, read())

    private fun own(session: StoppedSession): HeadStanding? =
        heads.standing(session).takeIf { it != HeadStanding.UNKNOWN }

    /** No head of splice's knows this plan, so the other sessions on the same route and model tell: an answer well
     *  after the newest refusal says it serves, and a refusal after this session's own reset that it is spent again,
     *  for [HELD_BY_ANOTHER_MS]. */
    private fun elsewhere(session: StoppedSession, now: List<Read>): HeadStanding {
        val model = session.stop?.model ?: return HeadStanding.UNKNOWN
        val ends = now.filter { it.record.route == session.record.route }.mapNotNull { it.end }
        val refusals = ends.mapNotNull { it.refused }.filter { it.model == model }
        val newest = refusals.maxOfOrNull { it.atMs } ?: 0L
        val proofFrom = maxOf(newest, session.ending.atMs) + PROOF_AFTER_MS
        return when {
            ends.mapNotNull { it.answered }.any { it.model == model && it.atMs >= proofFrom } -> HeadStanding.SERVES
            refusals.any { spentAgain(it, session.ending) } -> HeadStanding.HELD
            else -> HeadStanding.UNKNOWN
        }
    }

    /** Counted from its first try after that reset: others may go on writing to the session that was turned away. */
    private fun spentAgain(refusal: MetLimit, ending: SessionEnding): Boolean {
        val first = ending.resetMs?.let { reset -> refusal.tries.firstOrNull { it > reset } } ?: return false
        return clock() - first in 0 until HELD_BY_ANOTHER_MS && refusal.resetMs?.let { it <= clock() } != true
    }

    private fun read(): List<Read> = live().map { Read(it, conversation.read(it)) }

    private fun live(): List<SessionRecord> =
        sessions.read().filter { it.availability != SessionAvailability.GONE && it.sessionId != null }

    private fun stopped(read: Read): StoppedSession? {
        val row = read.record.sessionId?.let(endingOf::endingOf)
        val waits = row != null && StoppedSession(read.record, row, null).waits
        val stop = read.end?.stop?.takeIf { it.unknown == null || waits && closes(it, row) }
        val said = stop?.takeIf { row == null || !tells(row, waits, it) }
        return (said?.let { ending(it, read.record) } ?: row)
            ?.let { StoppedSession(read.record, it, read.end?.copy(stop = stop), rowed = said == null) }
    }

    /** splice's own row says why the turn ended, so the error the client wrote for it counts in any words. */
    private fun closes(stop: LimitStop, row: SessionEnding): Boolean = stop.atMs - row.atMs in 0..SAME_STOP_MS

    /** Whether [row] says how the turn that wrote [stop] ended. A newer row with nothing to wait for is a subagent's
     *  failure: it says nothing about the limit that its session stands at. */
    private fun tells(row: SessionEnding, waits: Boolean, stop: LimitStop): Boolean =
        stop.atMs - row.atMs <= SAME_STOP_MS && (waits || row.atMs <= stop.atMs)

    /** A session launched on a head of its own waits for that head, whether or not a row of its says so. */
    private fun ending(stop: LimitStop, record: SessionRecord): SessionEnding = SessionEnding(
        OutcomeTag.PLAN_LIMIT.wire,
        account = null,
        resetMs = stop.words.resetMs,
        atMs = stop.atMs,
        head = record.head ?: OTHER_PLAN,
    )
}

/** How a live session's conversation ends; null when it cannot be read. */
internal interface ConversationEnds {
    fun read(record: SessionRecord): ConversationEnd?

    /** Drops what was kept for sessions that are gone. */
    fun keepOnly(sessions: Set<String>)
}
