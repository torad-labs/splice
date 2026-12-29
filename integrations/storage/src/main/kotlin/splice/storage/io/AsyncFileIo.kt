// NEW: bounded process-wide filesystem lane for turn-path telemetry and state persistence.
package splice.storage.io

import kotlinx.serialization.Serializable
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.MonoClock
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One best-effort write handed to the [AsyncFileIo] lane — a perf/compact JSONL append, a usage
 * flush, a state-file rewrite.
 *
 * Named rather than left a bare `() -> Unit` (HD-22) because the seam carries a real contract the
 * shape does not: it runs on the single `splice-file-io` DAEMON thread, off the turn coroutine, so
 * it must not assume a coroutine context, must not block for long (it holds the one lane every
 * other writer queues behind), and MAY NEVER RUN AT ALL — [submit] returns false at the pending
 * cap and on executor rejection, and a daemon thread is not drained at JVM exit. Anything that must
 * happen is not one of these.
 *
 * The same role as `UsageHud.scheduleCoalesced`'s flush parameter, which exists only to be
 * submitted here, so both name this one type.
 */
public fun interface FileIoTask {
    public operator fun invoke()
}

/** One saturation episode: [dropped] tasks refused since the last report, [sinceStart] since the process began. */
public data class DropEpisode(public val dropped: Int, public val sinceStart: Int) {
    /** The sentence daemon.log carries for this episode. */
    public val line: String
        get() = "[async-file-io] $dropped task(s) dropped while the lane was saturated (pending cap or " +
            "rejection); $sinceStart since start\n"
}

/**
 * Where [AsyncFileIo] writes a drop episode. Runs ON the lane's worker thread, which owns the file, and writes the
 * line straight to it: a sink that submitted the line back would meet the same full lane that dropped the work.
 * Returns true once the line reached the file, and false (never throws) when it did not, so the episode is kept
 * and offered again before the worker's next task.
 */
public fun interface DropSink {
    public operator fun invoke(episode: DropEpisode): Boolean
}

/**
 * One bounded, process-wide lane for best-effort state/telemetry writes.
 *
 * Turn coroutines enqueue immutable payloads and continue; the daemon thread owns filesystem
 * latency. The explicit pending cap prevents observability from becoming a second unbounded queue.
 */
public object AsyncFileIo {
    private val pending = AtomicInteger()
    private val dropped = AtomicInteger()
    private val episodeDrops = AtomicInteger()
    private val accepted = AtomicLong()
    private val completed = AtomicLong()
    private val failed = AtomicLong()
    private val failedWrites = AtomicLong()
    private val running = AtomicInteger()
    private val peakPending = AtomicInteger()
    private val queueWaitMs = AtomicLong()
    private val runMs = AtomicLong()
    private val peakQueueWaitMs = AtomicLong()
    private val peakRunMs = AtomicLong()

    /** Process-wide work outcomes, independent of payload size and heap ownership estimates. */
    @Serializable
    public data class WorkSnapshot(
        val accepted: Long,
        val completed: Long,
        val failed: Long,
        val failedWrites: Long,
        val dropped: Int,
        val pending: Int,
        val running: Int,
        val scheduled: Int,
        val peakPending: Int,
        val elapsed: WorkElapsed,
    ) {
        /** A diagnostic observation: delayed timers are not runnable work to drain. */
        public val queued: Int get() = (pending - running - scheduled).coerceAtLeast(0)
    }

    /** Queue delay excludes scheduled timer delay; execution spans are elapsed, not CPU time. */
    @Serializable
    public data class WorkElapsed(
        val queueWaitMs: Long,
        val runMs: Long,
        val peakQueueWaitMs: Long,
        val peakRunMs: Long,
    )

    /** Counts only scalar transitions; no queued task or path escapes through diagnostics. */
    public val workSnapshot: WorkSnapshot
        get() = WorkSnapshot(
            accepted = accepted.get(),
            completed = completed.get(),
            failed = failed.get(),
            failedWrites = failedWrites.get(),
            dropped = dropped.get(),
            pending = pending.get(),
            running = running.get(),
            scheduled = executor.queue.count { task ->
                task is Delayed && task.getDelay(TimeUnit.MILLISECONDS) > 0L
            },
            peakPending = peakPending.get(),
            elapsed = WorkElapsed(
                queueWaitMs = queueWaitMs.get(),
                runMs = runMs.get(),
                peakQueueWaitMs = peakQueueWaitMs.get(),
                peakRunMs = peakRunMs.get(),
            ),
        )

    @Volatile
    private var dropSink: DropSink? = null
    private val pathLock = Any()

    /** The last accepted write of each path that still has one to run. */
    private val latestByPath = HashMap<Path, CompletableFuture<Boolean>>()
    private val pendingByPath = HashMap<Path, Int>()

    /** Accepted tasks that name the folder (or file) their write lands under, by that place: the slots a cleanup of
     *  that folder must wait for although the task's own file is not known until it runs. Guarded by [pathLock]. */
    private val owned = OwnedSlots()

    private class OwnedSlots {
        val byPlace = HashMap<Path, Int>()

        /** The owned tasks still waiting out their delay, each with its owner and its timer. Whoever takes a task out
         *  of here runs it, so its timer and [expediteUnder] never both do: a timer can be cancelled mid-run. */
        val waiting = HashMap<Runnable, Pair<Path, Future<*>>>()

        fun take(place: Path) {
            val _ = byPlace.merge(place, 1, Int::plus)
        }

        /** A count that reaches zero leaves the map, so a place with nothing pending is not listed. */
        fun release(place: Path) {
            val _ = byPlace.merge(place, -1) { held, step -> (held + step).takeIf { it > 0 } }
        }
    }

    /** Each path that has lost a write (refused by the lane or failed while running), with the wall time of its latest
     *  loss. Never cleared: a later write that lands does not bring the lost row back. */
    private val failedPaths = HashMap<Path, Long>()

    // Threads come from the platform factory, never from an ad-hoc `Thread(...)`: the factory owns
    // thread group and priority, and this lane only overrides the two properties that are its own
    // contract — the name (so a stack dump says which lane is blocked) and daemon-ness (so a
    // pending file write can never keep a dying JVM alive).
    private val threads = Executors.defaultThreadFactory()
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        threads.newThread(task).apply {
            name = "splice-file-io"
            isDaemon = true
        }
    }.apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }

    /** Queues [task], [delayMs] out when given. [owner] is the folder or file the task will write under, for a task
     *  whose file is not known until it runs (a delayed flush); a cleanup of a folder holding [owner] waits for the
     *  task through [pendingUnder]. A task with no [owner] writes nothing a folder's cleanup has to wait for. */
    public fun submit(delayMs: Long = 0L, owner: Path? = null, task: FileIoTask): Boolean {
        if (pending.incrementAndGet() > MAX_PENDING_TASKS) {
            pending.decrementAndGet()
            recordDrop()
            return false
        }
        val ownerKey = owner?.toAbsolutePath()?.normalize()
        if (ownerKey != null) synchronized(pathLock) { owned.take(ownerKey) }
        val releaseOwner = { if (ownerKey != null) synchronized(pathLock) { owned.release(ownerKey) } }
        peakPending.accumulateAndGet(pending.get(), ::maxOf)
        accepted.incrementAndGet()
        val queuedAt = MonoClock.nowMs()
        val guarded = Runnable {
            running.incrementAndGet()
            val startedAt = MonoClock.nowMs()
            val waited = (startedAt - queuedAt - delayMs.coerceAtLeast(0L)).coerceAtLeast(0L)
            queueWaitMs.addAndGet(waited)
            peakQueueWaitMs.accumulateAndGet(waited, ::maxOf)
            var successful = false
            try {
                reportDrops()
                task()
                successful = true
            } finally {
                val elapsed = (MonoClock.nowMs() - startedAt).coerceAtLeast(0L)
                runMs.addAndGet(elapsed)
                peakRunMs.accumulateAndGet(elapsed, ::maxOf)
                if (successful) completed.incrementAndGet() else failed.incrementAndGet()
                running.decrementAndGet()
                releaseOwner()
                pending.decrementAndGet()
            }
        }
        return try {
            if (delayMs > 0) {
                scheduleOwned(delayMs, ownerKey, guarded)
            } else {
                executor.execute(guarded)
            }
            true
        } catch (failure: RejectedExecutionException) {
            accepted.decrementAndGet()
            releaseOwner()
            pending.decrementAndGet()
            recordDrop()
            HandledFailures.record("async_file_io.submit_rejected", failure, LogSink {})
            false
        }
    }

    private fun scheduleOwned(delayMs: Long, owner: Path?, task: Runnable): Unit = synchronized(pathLock) {
        if (owner == null) {
            val _ = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            return
        }
        val timer = executor.schedule(
            { if (synchronized(pathLock) { owned.waiting.remove(task) } != null) task.run() },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
        owned.waiting[task] = owner to timer
    }

    /** Runs the delayed tasks that own a place below [root] now instead of when their delay ends, for a caller
     *  that is about to delete the folder and would only wait the delay out. */
    public fun expediteUnder(root: Path): Unit = synchronized(pathLock) {
        val normalized = root.toAbsolutePath().normalize()
        val early = owned.waiting.filterValues { (owner, _) -> owner.startsWith(normalized) }
        early.forEach { (task, held) ->
            owned.waiting.remove(task)
            held.second.cancel(false)
            executor.execute(task)
        }
    }

    /** An accepted file task and its read barrier share one path and one lane position. A refused or failed task
     * marks the path as having lost a write for the rest of the process: [awaitFile] then answers false, and
     * [settleFile] reports when the latest loss happened, apart from whether a write is still pending. */
    public fun submitFor(file: Path, task: FileIoTask): Boolean = synchronized(pathLock) {
        val key = file.toAbsolutePath().normalize()
        val settled = CompletableFuture<Boolean>()
        val accepted = submit {
            var written = false
            try {
                task()
                written = true
            } finally {
                synchronized(pathLock) {
                    if (!written) failedPaths[key] = System.currentTimeMillis()
                    val remaining = checkNotNull(pendingByPath[key]) - 1
                    if (remaining == 0) pendingByPath.remove(key) else pendingByPath[key] = remaining
                    val _ = latestByPath.remove(key, settled)
                }
                settled.complete(written)
            }
        }
        if (accepted) {
            pendingByPath[key] = (pendingByPath[key] ?: 0) + 1
            latestByPath[key] = settled
        } else {
            // The writes accepted before this one are still to run, so what a reader waits for stays theirs.
            failedPaths[key] = System.currentTimeMillis()
        }
        accepted
    }

    /** Named ownership preserves global lane metrics while exposing actual per-sink write outcomes. */
    public fun submitFor(file: Path, sink: FileIoSink, task: FileIoWrite): Boolean = sink.submit(file, task)

    /** Wait only for writes submitted before this read for [file], not all other heads' writes.
     * False means a write to it was ever refused or failed, or the bounded wait expired: the coverage answer, for a
     * reader that must not certify a file complete. A read-your-writes reader asks [settleFile] instead. */
    public fun awaitFile(file: Path, timeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS): Boolean =
        settleFile(file, timeoutMs).let { it.settled && it.lostAtMs == null }

    /** What a read-your-writes reader learns about one file: whether every write submitted before the read has run
     *  ([settled], false only when the bounded wait expired), and the wall time of the latest write to it that was
     *  lost, refused or failed ([lostAtMs], null when none ever was). The two are separate facts: a row lost hours
     *  ago is not a write still in flight, and a row that landed after it does not bring it back. */
    public data class FileSettle(public val settled: Boolean, public val lostAtMs: Long?)

    /** Wait for the writes submitted before this read for [file], whatever their outcome, and say which was lost. */
    public fun settleFile(file: Path, timeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS): FileSettle {
        val key = file.toAbsolutePath().normalize()
        val captured = synchronized(pathLock) { latestByPath[key] }
        val ran = awaitSettled(captured, timeoutMs)
        return FileSettle(ran, synchronized(pathLock) { failedPaths[key] })
    }

    /** A directory inventory needs all already-submitted live-file writes before it lists files: true once they have
     *  run, within [timeoutMs] for all of them together, and none of the directory's files ever lost a write. */
    public fun awaitDirectory(dir: Path, timeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS): Boolean {
        val root = dir.toAbsolutePath().normalize()
        val captured = synchronized(pathLock) { latestByPath.filterKeys { it.parent == root }.values.toList() }
        val deadline = MonoClock.nowMs() + timeoutMs
        return captured.all { write -> awaitSettled(write, (deadline - MonoClock.nowMs()).coerceAtLeast(0L)) } &&
            synchronized(pathLock) { failedPaths.keys.none { it.parent == root } }
    }

    /** True once [write] has completed, written or not; false when the bounded wait expired or was interrupted. A
     *  write that did not land is in [failedPaths] before its future completes, so callers read the loss there. */
    private fun awaitSettled(write: CompletableFuture<Boolean>?, timeoutMs: Long): Boolean = try {
        write?.get(timeoutMs, TimeUnit.MILLISECONDS)
        true
    } catch (failure: TimeoutException) {
        HandledFailures.record("async_file_io.await_timeout", failure, LogSink {})
        false
    } catch (failure: InterruptedException) {
        HandledFailures.record("async_file_io.await_interrupted", failure, LogSink {})
        false
    }

    /** The writes still to run below one folder, delayed or runnable: [count] of them, at [paths]. */
    public data class PendingWrites(public val count: Int, public val paths: List<Path>)

    /** What a cleanup of [root] has to wait for: the not-done writes to a file below it ([submitFor]) and the
     *  not-done tasks that named a place below it as their owner ([submit]), and nothing else. A write another
     *  folder owns, or a task that names no owner, is not this folder's, however long the lane holds it. Read only. */
    public fun pendingUnder(root: Path): PendingWrites = synchronized(pathLock) {
        val normalized = root.toAbsolutePath().normalize()
        val files = pendingByPath.filterKeys { it.startsWith(normalized) }
        val ownedHere = owned.byPlace.filterKeys { it.startsWith(normalized) }
        PendingWrites(files.values.sum() + ownedHere.values.sum(), (files.keys + ownedHere.keys).distinct())
    }

    /** An operation that deliberately hides a write exception still reports its diagnostic outcome. */
    public fun reportWriteFailure() {
        failedWrites.incrementAndGet()
    }

    /** Total tasks dropped since process start (pending cap exceeded or executor rejection). */
    public fun droppedCount(): Int = dropped.get()

    /** Where drop episodes are written; null (the start) keeps them counted until a sink is set. */
    public fun reportDropsTo(sink: DropSink?) {
        dropSink = sink
    }

    // The lane cannot report its own saturation through itself: daemon.log is one of its writes, and a line
    // submitted into a full lane is refused like the work it reports. So the worker thread, which owns the file,
    // writes the episode itself before it starts its next task, and the drain marker is such a task, so a
    // shutdown flush cannot finish ahead of a pending report. The count falls only by what was written: a
    // refused write keeps it, and a drop that lands meanwhile is still counted.
    private fun recordDrop() {
        dropped.incrementAndGet()
        episodeDrops.incrementAndGet()
    }

    private fun reportDrops() {
        val sink = dropSink ?: return
        val episode = episodeDrops.get()
        if (episode > 0 && sink(DropEpisode(episode, dropped.get()))) episodeDrops.addAndGet(-episode)
    }

    /** Wait for all currently runnable work; delayed tasks remain delayed. Intended for reads/tests/shutdown. */
    public fun drain(timeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS): Boolean {
        val latch = CountDownLatch(1)
        if (!submit { latch.countDown() }) return false
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private const val MAX_PENDING_TASKS = 2_048
    private const val DEFAULT_DRAIN_TIMEOUT_MS = 5_000L
}
