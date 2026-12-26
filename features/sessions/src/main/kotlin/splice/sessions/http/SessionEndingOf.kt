// NEW: Oct 10, 2026 — step 3: a session whose newest request splice turned away at a limit, or for want of a
// credential, says so on its row, so Sessions and Teams can draw At limit and Signed out.
//
// A third SessionRowFacts member, by the four properties that file names: the daemon supplies it (each head's perf
// rows as they are appended), features/sessions cannot reach it, it answers about ONE session, and it writes its own
// key. Which endings hold a session back is the daemon's call (SessionsWiring); this only carries the one it hands.
package splice.sessions.http

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.perf.OutcomeTag
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute

/** How the session's newest request ended, when that ending holds it back: the outcome tag, the account it was on,
 *  when the spent window comes back (null when the provider named none), when it ended, and the head that turned it
 *  away (null when unknown), how many times splice re-sent it before it gave up (0 for a request turned away), and
 *  when its run of refusals began: the first request splice gave up on since the session's last clean answer. */
public data class SessionEnding(
    val outcome: String,
    val account: String?,
    val resetMs: Long?,
    val atMs: Long,
    val head: String? = null,
    val retries: Long = 0,
    val recovery: SessionEndingRecovery = SessionEndingRecovery(),
) {
    public val runSinceMs: Long? get() = recovery.runSinceMs

    /** A held request cut by restart can be taken up at its retained reset. */
    public val resumeAtMs: Long? get() = (recovery.resumeAtMs ?: resetMs)
        .takeIf { outcome == OutcomeTag.RESTARTED.wire }

    /** When the session can be told to go on: [marginMs] after a reset the provider stated, while splice's own time
     *  for its next try stands as it is. */
    public fun wakeAtMs(marginMs: Long): Long? = resetMs?.let { (resumeAtMs ?: it) + marginMs } ?: resumeAtMs

    internal fun json() = buildJsonObject {
        put("outcome", outcome)
        account?.let { put("account", it) }
        resetMs?.let { put("reset_ms", it) }
        resumeAtMs?.let { put("resume_at_ms", it) }
        if (retries > 0) put("retries", retries)
        runSinceMs?.let { put("run_since_ms", it) }
    }
}

/** The refusal run's beginning and a restart's retained wake time, independently of quota reset reporting. */
public data class SessionEndingRecovery(
    val runSinceMs: Long? = null,
    val resumeAtMs: Long? = null,
)

/** The daemon's newest ending per session, read per row. Null = nothing holds the session back. */
public fun interface SessionEndingOf {
    public fun endingOf(sessionId: String): SessionEnding?

    /** `ended_by`, or nothing. */
    public fun write(record: SessionRecord, target: JsonObjectBuilder) {
        val ending = record.sessionId?.let { endingOf(it) } ?: return
        // a head's limit holds the session only while it runs there: moved onto another command, it is that one's.
        // A door session names no head, so the provider its newest ending names is the one it waits on.
        if (record.route !is SessionRoute.Door && record.head != (ending.head ?: record.head)) return
        target.put("ended_by", ending.json())
    }
}

/** A control plane with no perf rows wired: every row keeps its `ended_by` absent. */
internal object NoSessionEnding : SessionEndingOf {
    override fun endingOf(sessionId: String): SessionEnding? = null
}
