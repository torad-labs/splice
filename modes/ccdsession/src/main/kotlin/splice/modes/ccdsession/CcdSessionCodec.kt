// NEW: JSON codec for ccd_session buckets, index, tasks, and chapters.
package splice.modes.ccdsession

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.time.Instant
import java.time.format.DateTimeParseException

private const val F_TASK_ID = "task_id"
private const val F_SESSION_ID = "session_id"
private const val F_TITLE = "title"
private const val F_TLDR = "tldr"
private const val F_PROMPT = "prompt"
private const val F_CWD = "cwd"
private const val F_STATE = "state"
private const val F_CREATED_AT = "created_at"
private const val F_STARTED_SESSION_ID = "started_session_id"
private const val F_CLAIMED_BY = "claimed_by"
private const val F_DISMISS_ON_RELEASE = "dismiss_on_release"
private const val F_CLAIMED_AT = "claimed_at"
private const val F_CLAIM_ID = "claim_id"
private const val F_SUMMARY = "summary"

internal class CcdSessionCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun taskJson(task: SuggestedTask): JsonObject = buildJsonObject {
        putAsked(this, task)
        put(F_CWD, task.content.cwd?.let(::JsonPrimitive) ?: JsonNull)
        put(F_STATE, task.state.wire)
        if (task.claim?.dismissOnRelease == true) put(F_DISMISS_ON_RELEASE, true)
        put(F_CREATED_AT, task.createdAt)
        put(F_STARTED_SESSION_ID, task.startedSessionId?.let(::JsonPrimitive) ?: JsonNull)
    }

    /** What a claim answers: the task, and the claim its holder names when it gives the task back. */
    fun claimedJson(task: SuggestedTask): JsonObject = buildJsonObject {
        put("task", taskJson(task))
        task.claim?.let { put(F_CLAIM_ID, it.id) }
    }

    fun chapterJson(chapter: ChapterMark): JsonObject = buildJsonObject {
        put(F_SESSION_ID, chapter.sessionId)
        put(F_TITLE, chapter.title)
        put(F_SUMMARY, chapter.summary?.let(::JsonPrimitive) ?: JsonNull)
        put(F_CREATED_AT, chapter.createdAt)
    }

    fun encodeBucket(bucket: SessionBucket): String = buildJsonObject {
        put("active", buildJsonArray { bucket.active.forEach { add(encodeStoredTask(it)) } })
        put("resolved", buildJsonArray { bucket.resolved.forEach { add(encodeStoredTask(it)) } })
        put("chapters", buildJsonArray { bucket.chapters.forEach { add(chapterJson(it)) } })
    }.toString()

    fun decodeBucket(raw: String?): SessionBucket {
        val obj = raw?.let { JsonScalars.objectOrNull(json, it) } ?: return SessionBucket()
        val active = decodeTasks(obj["active"] as? JsonArray)
        val resolved = decodeTasks(obj["resolved"] as? JsonArray)
        val chapters = decodeChapters(obj["chapters"] as? JsonArray)
        return SessionBucket(active.toMutableList(), resolved.toMutableList(), chapters.toMutableList())
    }

    fun encodeIndex(index: GlobalIndex): String = buildJsonObject {
        put("sessions", buildJsonArray { index.sessions.forEach { add(JsonPrimitive(it)) } })
        put(
            "tasks",
            buildJsonObject {
                index.taskToSession.forEach { (id, session) -> put(id, session) }
            },
        )
    }.toString()

    fun decodeIndex(raw: String?): GlobalIndex {
        val obj = raw?.let { JsonScalars.objectOrNull(json, it) } ?: return GlobalIndex()
        val sessions = LinkedHashSet<String>()
        (obj["sessions"] as? JsonArray)?.forEach { elem ->
            JsonScalars.str(elem)?.takeIf(String::isNotBlank)?.let(sessions::add)
        }
        val map = LinkedHashMap<String, String>()
        (obj["tasks"] as? JsonObject)?.forEach { (k, v) ->
            JsonScalars.str(v)?.takeIf(String::isNotBlank)?.let { map[k] = it }
        }
        return GlobalIndex(sessions, map)
    }

    /** What a task's row starts with, on the wire and in the store alike. */
    private fun putAsked(row: JsonObjectBuilder, task: SuggestedTask) {
        row.put(F_TASK_ID, task.taskId)
        row.put(F_SESSION_ID, task.sessionId)
        row.put(F_TITLE, task.content.title)
        row.put(F_TLDR, task.content.tldr)
        row.put(F_PROMPT, task.content.prompt)
    }

    private fun encodeStoredTask(task: SuggestedTask): JsonObject = buildJsonObject {
        putAsked(this, task)
        task.content.cwd?.let { put(F_CWD, it) }
        put(F_STATE, task.state.wire)
        put(F_CREATED_AT, task.createdAt)
        task.startedSessionId?.let { put(F_STARTED_SESSION_ID, it) }
        task.claim?.let {
            put(F_CLAIMED_BY, it.surface)
            put(F_CLAIMED_AT, it.at.toString())
            put(F_CLAIM_ID, it.id)
            if (it.dismissOnRelease) put(F_DISMISS_ON_RELEASE, true)
        }
    }

    private fun decodeTasks(array: JsonArray?): List<SuggestedTask> = array.orEmpty().mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val id = JsonScalars.str(obj, F_TASK_ID) ?: return@mapNotNull null
        val sessionId = JsonScalars.str(obj, F_SESSION_ID) ?: return@mapNotNull null
        val state = TaskState.entries.firstOrNull { it.wire == JsonScalars.str(obj, F_STATE) } ?: TaskState.PENDING
        val content = TaskContent(
            title = JsonScalars.str(obj, F_TITLE).orEmpty(),
            tldr = JsonScalars.str(obj, F_TLDR).orEmpty(),
            prompt = JsonScalars.str(obj, F_PROMPT).orEmpty(),
            cwd = JsonScalars.str(obj, F_CWD),
        )
        SuggestedTask(
            taskId = id,
            sessionId = sessionId,
            content = content,
            state = state,
            createdAt = JsonScalars.str(obj, F_CREATED_AT).orEmpty(),
            startedSessionId = JsonScalars.str(obj, F_STARTED_SESSION_ID),
            claim = decodeClaim(obj),
        )
    }

    /** A claim kept without a time that reads counts from the epoch, so its task is offered again. */
    private fun decodeClaim(obj: JsonObject): TaskClaim? = JsonScalars.str(obj, F_CLAIMED_BY)?.let { surface ->
        TaskClaim(
            surface,
            JsonScalars.str(obj, F_CLAIMED_AT)?.let(::claimedAt) ?: Instant.EPOCH,
            id = JsonScalars.str(obj, F_CLAIM_ID).orEmpty(),
            dismissOnRelease = obj[F_DISMISS_ON_RELEASE] == JsonPrimitive(true),
        )
    }

    private fun claimedAt(kept: String): Instant? = try {
        Instant.parse(kept)
    } catch (failure: DateTimeParseException) {
        HandledFailures.record("modes.ccdsession.claimedAt", failure)
        null
    }

    private fun decodeChapters(array: JsonArray?): List<ChapterMark> = array.orEmpty().mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val sessionId = JsonScalars.str(obj, F_SESSION_ID) ?: return@mapNotNull null
        val title = JsonScalars.str(obj, F_TITLE) ?: return@mapNotNull null
        ChapterMark(
            sessionId = sessionId,
            title = title,
            summary = JsonScalars.str(obj, F_SUMMARY),
            createdAt = JsonScalars.str(obj, F_CREATED_AT).orEmpty(),
        )
    }
}
