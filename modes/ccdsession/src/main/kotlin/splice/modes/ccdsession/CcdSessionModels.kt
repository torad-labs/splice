// NEW: ccd-session mode data structures and bounds (modes/ccdsession).
package splice.modes.ccdsession

import java.time.Instant

// why: matches the Desktop suggested-task queue cap so pending chips never grow unbounded per session.
internal const val MAX_PENDING_SUGGESTIONS = 20

// why: keeps the last 100 resolved task records per session (contract with the task bridge & dismiss_task).
internal const val MAX_RESOLVED_TASKS = 100

// why: matches the Desktop schema maximum length for a suggested task title.
internal const val MAX_TITLE_CHARS = 200

// why: matches the Desktop schema maximum length for a suggested task tldr summary.
internal const val MAX_TLDR_CHARS = 2000

// why: matches the Desktop schema maximum length for a suggested task prompt body.
internal const val MAX_PROMPT_CHARS = 32_000

// why: caps each pending item's title in spawn_task's summary line so tool output stays readable.
internal const val MAX_LIST_TITLE_CHARS = 120

// why: a claim lasts from the press to the resolve that follows it, with one message sent in between. Past this, what
// claimed the task is gone, and the task is offered again instead of staying in flight for good.
internal const val CLAIM_LEASE_SECONDS = 60L

// why: a session has a handful of chapters; this only stops one that marks them without end.
internal const val MAX_CHAPTERS = 100

// why: nothing tells a mode that a session is gone, so the store keeps the sessions written to last and forgets
// the rest.
internal const val MAX_KEPT_SESSIONS = 1000

internal enum class TaskState(val wire: String) {
    PENDING("pending"),
    IN_FLIGHT("in_flight"),
    STARTED("started"),
    HERE("here"),
    DISMISSED("dismissed"),
    EXPIRED("expired"),
}

internal data class TaskContent(
    val title: String,
    val tldr: String,
    val prompt: String,
    val cwd: String?,
)

internal data class SuggestedTask(
    val taskId: String,
    val sessionId: String,
    val content: TaskContent,
    val state: TaskState,
    val createdAt: String,
    val startedSessionId: String? = null,
    val claim: TaskClaim? = null,
)

/** Who holds an in-flight task ([surface]: console, phone) and since when. Only the holder is told [id], so a
 *  `released` names the claim it gives back; a claim an earlier build kept has none and ends with its lease. */
internal data class TaskClaim(
    val surface: String,
    val at: Instant,
    val id: String,
    val dismissOnRelease: Boolean = false,
)

/** What a surface says came of a task: [outcome], the session a `started` began and the claim a `released` gives back. */
internal data class TaskResolution(val outcome: String, val startedSessionId: String?, val claimId: String?)

internal data class ChapterMark(
    val sessionId: String,
    val title: String,
    val summary: String?,
    val createdAt: String,
)

internal data class SessionBucket(
    val active: MutableList<SuggestedTask> = mutableListOf(),
    val resolved: MutableList<SuggestedTask> = mutableListOf(),
    val chapters: MutableList<ChapterMark> = mutableListOf(),
)

internal data class GlobalIndex(
    val sessions: LinkedHashSet<String> = LinkedHashSet(),
    val taskToSession: LinkedHashMap<String, String> = LinkedHashMap(),
)
