// NEW: thread-safe persistence for ccd_session suggested tasks and chapters.
package splice.modes.ccdsession

import splice.modes.api.ModeStore
import java.security.SecureRandom
import java.time.Clock

// why: task IDs are `task_` followed by 8 lowercase hex digits (4 random bytes).
private const val TASK_ID_BYTES = 4

// why: a claim's id only has to differ from the claims the same task had before it.
private const val CLAIM_ID_BYTES = 8
private const val INDEX_KEY = "_index"

// why: the store turns every character but letters, digits, `-` and `_` into `_`, so each of these ids would share
// the index's file.
private val INDEX_NAMESAKE = Regex("[^A-Za-z0-9-]index")

internal class CcdSessionStore(
    private val codec: CcdSessionCodec,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
) {
    private val lock = Any()
    private val queue = CcdTaskQueue()

    fun spawn(store: ModeStore, sessionId: String, content: TaskContent): SpawnResult = synchronized(lock) {
        val index = codec.decodeIndex(store.read(INDEX_KEY))
        val bucket = load(store, sessionId)
        val evicted = queue.evictIfFull(bucket)
        val trimmed = content.copy(
            title = content.title.trim().take(MAX_TITLE_CHARS),
            tldr = content.tldr.trim().take(MAX_TLDR_CHARS),
        )
        val task = SuggestedTask(
            taskId = newTaskId(index),
            sessionId = sessionId,
            content = trimmed,
            state = TaskState.PENDING,
            createdAt = clock.instant().toString(),
        )
        bucket.active.add(task)
        index.taskToSession[task.taskId] = sessionId
        save(store, sessionId, bucket, index)
        val pending = bucket.active.filter { it.state == TaskState.PENDING }
        SpawnResult(task, pending.size, evicted, pending)
    }

    fun dismiss(store: ModeStore, sessionId: String, taskId: String): DismissOutcome = synchronized(lock) {
        val index = codec.decodeIndex(store.read(INDEX_KEY))
        val bucket = load(store, sessionId)
        val activeIdx = bucket.active.indexOfFirst { it.taskId == taskId }
        if (activeIdx >= 0) {
            val updated = queue.resolveActive(bucket, activeIdx, "withdraw", null)
            save(store, sessionId, bucket, index)
            return if (updated?.claim != null) DismissOutcome.InFlight else DismissOutcome.Withdrawn
        }
        queue.priorDismissOutcome(bucket, taskId)
    }

    fun markChapter(store: ModeStore, sessionId: String, title: String, summary: String?): ChapterMark =
        synchronized(lock) {
            val index = codec.decodeIndex(store.read(INDEX_KEY))
            val bucket = load(store, sessionId)
            val mark = ChapterMark(
                sessionId = sessionId,
                title = title.trim(),
                summary = summary?.trim()?.takeIf(String::isNotEmpty),
                createdAt = clock.instant().toString(),
            )
            bucket.chapters.add(mark)
            while (bucket.chapters.size > MAX_CHAPTERS) bucket.chapters.removeAt(0)
            save(store, sessionId, bucket, index)
            mark
        }

    fun listTasks(store: ModeStore, sessionFilter: String?): List<SuggestedTask> = synchronized(lock) {
        sessionsFor(store, sessionFilter).flatMap { sid ->
            val bucket = load(store, sid)
            bucket.active + bucket.resolved
        }
    }

    fun listChapters(store: ModeStore, sessionFilter: String?): List<ChapterMark> = synchronized(lock) {
        sessionsFor(store, sessionFilter).flatMap { sid -> load(store, sid).chapters }
    }

    fun claim(store: ModeStore, taskId: String, surface: String): ClaimOutcome = synchronized(lock) {
        val index = codec.decodeIndex(store.read(INDEX_KEY))
        val sessionId = index.taskToSession[taskId] ?: return ClaimOutcome.NotFound
        val bucket = load(store, sessionId)
        val activeIdx = bucket.active.indexOfFirst { it.taskId == taskId }
        if (activeIdx >= 0) {
            val task = bucket.active[activeIdx]
            if (task.state == TaskState.IN_FLIGHT) return ClaimOutcome.InFlight
            val claim = TaskClaim(surface, clock.instant(), randomHex(CLAIM_ID_BYTES))
            val claimed = task.copy(state = TaskState.IN_FLIGHT, claim = claim)
            bucket.active[activeIdx] = claimed
            save(store, sessionId, bucket, index)
            return ClaimOutcome.Claimed(claimed)
        }
        if (bucket.resolved.any { it.taskId == taskId }) ClaimOutcome.NotPending else ClaimOutcome.NotFound
    }

    fun resolve(store: ModeStore, taskId: String, asked: TaskResolution): ResolveOutcome =
        synchronized(lock) {
            val index = codec.decodeIndex(store.read(INDEX_KEY))
            val sessionId = index.taskToSession[taskId] ?: return ResolveOutcome.NotFound
            // A late confirmation of actual delivery wins over a pending dismissal.
            val bucket = codec.decodeBucket(store.read(bucketKey(sessionId)))
            val activeIdx = bucket.active.indexOfFirst { it.taskId == taskId }
            if (activeIdx < 0) return ResolveOutcome.NotFound
            // A release gives back one claim. The task may be held under a newer one by now, which stays.
            val held = bucket.active[activeIdx].claim
            val namesAnotherClaim = held != null && held.id != asked.claimId
            if (asked.outcome == "released" && namesAnotherClaim) return ResolveOutcome.ClaimNotHeld
            val updated = queue.resolveActive(bucket, activeIdx, asked.outcome, asked.startedSessionId)
                ?: return ResolveOutcome.BadRequest("unknown outcome '${asked.outcome}'")
            save(store, sessionId, bucket, index)
            ResolveOutcome.Resolved(updated)
        }

    private fun sessionsFor(store: ModeStore, filter: String?): List<String> =
        if (filter != null) listOf(filter) else codec.decodeIndex(store.read(INDEX_KEY)).sessions.toList()

    /** What [sessionId] holds now, with every claim whose lease has run out back in the queue. */
    private fun load(store: ModeStore, sessionId: String): SessionBucket =
        codec.decodeBucket(store.read(bucketKey(sessionId))).also { queue.releaseLapsed(it, clock.instant()) }

    /** Keeps [bucket] as [sessionId]'s, the newest session in [index]; the index then names only the tasks the bucket
     *  still holds, and the oldest sessions past [MAX_KEPT_SESSIONS] are forgotten, their files emptied. */
    private fun save(store: ModeStore, sessionId: String, bucket: SessionBucket, index: GlobalIndex) {
        val held = (bucket.active + bucket.resolved).map { it.taskId }.toSet()
        index.taskToSession.entries.removeIf { it.value == sessionId && it.key !in held }
        index.sessions.remove(sessionId)
        index.sessions.add(sessionId)
        val forgotten = index.sessions.take((index.sessions.size - MAX_KEPT_SESSIONS).coerceAtLeast(0))
        forgotten.forEach { gone ->
            index.sessions.remove(gone)
            index.taskToSession.values.removeIf { it == gone }
            store.write(bucketKey(gone), codec.encodeBucket(SessionBucket()))
        }
        store.write(bucketKey(sessionId), codec.encodeBucket(bucket))
        store.write(INDEX_KEY, codec.encodeIndex(index))
    }

    /** Where [sessionId]'s bucket is kept. A session named like the index lost its bucket to it before this, so there
     *  is no earlier one to move. */
    private fun bucketKey(sessionId: String): String =
        if (INDEX_NAMESAKE.matches(sessionId)) "session-$sessionId" else sessionId

    private fun newTaskId(index: GlobalIndex): String {
        while (true) {
            val id = "task_" + randomHex(TASK_ID_BYTES)
            if (id !in index.taskToSession) return id
        }
    }

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
}
