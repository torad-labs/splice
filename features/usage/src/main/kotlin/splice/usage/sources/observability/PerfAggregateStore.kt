package splice.usage.sources.observability

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfHistoryRead
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfSinkStatus
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.observability.runtime.PerfWorkPhase
import splice.storage.io.AsyncFileIo
import splice.storage.io.FileIoSink
import splice.storage.io.PerfWorkBudget
import java.io.IOException
import java.nio.file.Path

/** Durable minute replacements and retained hourly history, usable without a running daemon. */
internal class PerfAggregateStore(directory: Path, private val identity: PerfIdentity, private val clock: WallClock) :
    PerfHistory, AutoCloseable {
    private val files = PerfHistoryFiles(directory)
    private val writer = PerfHistoryWriter(directory)
    private val sink = FileIoSink(HISTORY_SINK, clock)
    private val issues = LinkedHashMap<String, PerfIssue>()
    private val retention = PerfHistoryRetention(files)
    public val costs: PerfSourceCosts = PerfSourceCosts()
    private val reads = PerfHistoryReader(files, costs)
    private var closed = false
    private var durableUntil = 0L
    private var writable = false
    private var unflushedPages = 0
    private var previousIdentity: PerfIdentity? = null

    init {
        if (writer.uncertain()) issue(PerfIssue("checkpoint_uncertain", HISTORY_SINK))
        try {
            files.readCheckpoint()?.let { saved ->
                durableUntil = saved.durableUntilMs
                previousIdentity = saved.identity
                saved.issues.forEach(::issue)
                if (!saved.clean) {
                    issue(
                        PerfIssue("checkpoint_uncertain", HISTORY_SINK, detail = "after ${saved.durableUntilMs}"),
                    )
                }
            }
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.read_checkpoint_io", failure)
            issue(PerfIssue("checkpoint_read_error", HISTORY_SINK))
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_aggregate_store.read_checkpoint_malformed", failure)
            issue(PerfIssue("checkpoint_malformed", HISTORY_SINK))
        }
    }

    /** Call once at daemon startup. Offline readers never acquire or dirty the writable session. */
    @Synchronized
    public fun openWriter(): Boolean {
        if (closed) return false
        if (writable) return true
        writable = try {
            require(PerfHistorySize.identity(identity) <= MAX_IDENTITY_BYTES) { "history identity size limit" }
            writer.open(clock())
            previousIdentity?.let { saved ->
                if (saved.bootId != identity.bootId) issue(PerfIssue("boot_changed", HISTORY_SINK))
                if (saved.build != identity.build) issue(PerfIssue("build_changed", HISTORY_SINK))
                if (saved.configRevision != identity.configRevision) issue(PerfIssue("config_changed", HISTORY_SINK))
            }
            true
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.open_writer_io", failure)
            issue(PerfIssue("writer_open_failed", HISTORY_SINK))
            false
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_aggregate_store.open_writer_identity", failure)
            issue(PerfIssue("writer_identity_limit", HISTORY_SINK))
            false
        }
        return writable
    }

    @Synchronized
    override fun append(snapshot: PerfAggregateSnapshot): Boolean {
        val phase = PerfWorkPhase.tryCheckpoint() ?: return rejectCheckpoint("phase_unavailable")
        return phase.use { append(snapshot, null, it) }
    }

    /** The producer already awaits the phase before allocating its detached snapshot. */
    @Synchronized
    internal fun appendOwned(
        snapshot: PerfAggregateSnapshot,
        lease: PerfWorkBudget.Lease,
        phase: PerfWorkPhase.Lease,
        onSettled: PerfCheckpointSettlement = PerfCheckpointSettlement {},
    ): Boolean = append(snapshot, lease, phase, onSettled, minutePage = true)

    private fun append(
        snapshot: PerfAggregateSnapshot,
        snapshotLease: PerfWorkBudget.Lease?,
        phase: PerfWorkPhase.Lease,
        onSettled: PerfCheckpointSettlement = PerfCheckpointSettlement {},
        minutePage: Boolean = false,
    ): Boolean {
        val charge = StoreAppendCharge(snapshot, openWriter())
        val earlyRejection = charge.rejection
        if (earlyRejection != null) {
            return if (earlyRejection == "writer_unavailable") {
                sink.reject(earlyRejection)
                false
            } else {
                rejectCheckpoint(earlyRejection)
            }
        }
        val admittedCharge = requireNotNull(charge.bytes)
        val targetBytes = admittedCharge + PERF_HISTORY_WORK_BYTES
        val admission = if (snapshotLease == null) {
            PerfWorkBudget.acquireWithOutcome(targetBytes)
        } else {
            snapshotLease.transferWithOutcome(targetBytes)
        }
        val lease = admission.lease
        if (lease == null) {
            val refusal = requireNotNull(admission.refusal)
            return rejectCheckpoint(
                reason = "history_memory",
                requestedBytes = refusal.requestedBytes,
                targetBytes = targetBytes,
                leasedBytes = refusal.accounting.leasedBytes,
            )
        }
        var writing = phase
        var accepted = false
        return try {
            writing = phase.transferCheckpoint()
            val transferred = writing
            val frozen = if (snapshotLease == null) PerfHistoryFormat.frozen(snapshot) else snapshot
            accepted = AsyncFileIo.submitFor(files.checkpoint, sink) {
                transferred.use {
                    lease.use {
                        persist(frozen, minutePage).also(onSettled::settle)
                    }
                }
            }
            accepted
        } finally {
            if (!accepted) {
                lease.close()
                writing.close()
            }
        }
    }

    @Synchronized
    internal fun rejectCheckpoint(
        reason: String = "unclassified",
        requestedBytes: Long? = null,
        targetBytes: Long? = null,
        leasedBytes: Long? = null,
    ): Boolean {
        sink.reject(reason, requestedBytes, targetBytes, leasedBytes)
        issue(PerfIssue("checkpoint_dropped", HISTORY_SINK))
        return false
    }

    override fun read(fromMs: Long, untilMs: Long): PerfHistoryRead {
        require(fromMs >= 0 && untilMs > fromMs) { "history interval must be positive and ordered" }
        return reads.read(fromMs, untilMs, clock(), evidence(), sink.status())
    }

    override fun status(): PerfSinkStatus = sink.status()

    @Synchronized
    internal fun reportUnflushedPages(count: Int) {
        if (count <= 0) return
        unflushedPages = count
        issue(PerfIssue("checkpoint_pages_unflushed", HISTORY_SINK, count.toLong()))
    }

    override fun close(): Unit = close(AGGREGATE_CLOSE_SETTLE_MS)

    /** Closes once the queued checkpoint has landed, or after [settleMs] without it; the session then reads unclean. */
    public fun close(settleMs: Long) {
        synchronized(this) { closed = true }
        if (!writable) return
        try {
            val settled = AsyncFileIo.awaitFile(files.checkpoint, settleMs)
            val status = sink.status()
            if (status.pending > 0L) return
            val clean = settled && status.failed + status.dropped == 0L && unflushedPages == 0
            files.lock().use {
                files.checkpoint(PerfHistoryCheckpoint(identity, durableUntil, clean, evidence()))
                if (clean) writer.clean()
            }
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.close_checkpoint", failure)
            issue(PerfIssue("close_checkpoint_failed", HISTORY_SINK))
        } finally {
            writer.close()
        }
    }

    private fun persist(snapshot: PerfAggregateSnapshot, minutePage: Boolean): Boolean = try {
        files.lock().use {
            retention.maintain(clock()).forEach(::issue)
            val cutoff = PerfHistoryFormat.hour(clock() - PERF_DAY_MS)
            snapshot.points.groupBy { PerfHistoryFormat.minute(it.fromMs) }.forEach { (minute, points) ->
                writeRetained(snapshot, minute, points, cutoff)
            }
            if (!minutePage && snapshot.untilMs < durableUntil) {
                issue(PerfIssue("clock_or_checkpoint_reordered", HISTORY_SINK))
            }
            durableUntil = maxOf(durableUntil, snapshot.untilMs)
            retention.maintain(clock()).forEach(::issue)
            files.checkpoint(PerfHistoryCheckpoint(identity, durableUntil, issues = evidence()))
            costs.disk(files.inventory().sumOf { it.bytes })
        }
        true
    } catch (failure: IOException) {
        HandledFailures.record("perf_aggregate_store.persist_io", failure)
        issue(PerfIssue("checkpoint_write_error", HISTORY_SINK))
        false
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("perf_aggregate_store.persist_malformed", failure)
        issue(PerfIssue("checkpoint_malformed", HISTORY_SINK))
        false
    }

    private fun writeRetained(
        snapshot: PerfAggregateSnapshot,
        minute: Long,
        points: List<PerfAggregatePoint>,
        cutoff: Long,
    ) {
        if (minute < cutoff || files.sealedHour(minute)) {
            issue(PerfIssue("late_checkpoint_expired", HISTORY_SINK))
        } else {
            writeMinute(snapshot, minute, points)
        }
    }

    private fun writeMinute(snapshot: PerfAggregateSnapshot, minute: Long, points: List<PerfAggregatePoint>) {
        val until = minOf(minute + PERF_MINUTE_MS, snapshot.untilMs)
        val current = files.existing(minute, PERF_MINUTE_MS)
        val revisions = current?.revisions.orEmpty().toMutableMap()
        val identityKey = snapshot.identity.toString()
        if (snapshot.untilMs < (revisions[identityKey] ?: Long.MIN_VALUE)) return
        val previous = current?.snapshots.orEmpty().associateBy { it.identity }.toMutableMap()
        val part = snapshot.copy(
            fromMs = minute,
            untilMs = until,
            points = points,
            coverage = snapshot.coverage.copy(
                requestedFromMs = minute,
                requestedUntilMs = until,
                observedMs = minOf(snapshot.coverage.observedMs, (until - minute).coerceAtLeast(0L)),
            ),
        )
        val merged = PerfHistoryFormat.merge(previous[snapshot.identity], part)
        if (merged == previous[snapshot.identity]) return
        previous[snapshot.identity] = merged
        revisions[identityKey] = snapshot.untilMs
        retention.reserve(clock()).forEach(::issue)
        files.write(
            PerfHistoryFile(
                resolutionMs = PERF_MINUTE_MS,
                fromMs = minute,
                snapshots = previous.values.toList(),
                revisions = revisions,
            ),
        )
    }

    @Synchronized
    private fun issue(value: PerfIssue) {
        val old = issues[value.code]
        if (old != null || issues.size < MAX_STORE_ISSUES) {
            issues[value.code] = value.copy(
                count = (old?.count ?: 0L) + value.count,
            )
        }
    }

    @Synchronized
    private fun evidence(): List<PerfIssue> = issues.values.toList()
}

// Admit at most 4 MiB for a pending history snapshot so asynchronous persistence cannot retain arbitrary producer state.
private const val MAX_PENDING_BYTES = 4L * 1_024 * 1_024

// Retain sixty-four distinct store issue codes; repeated occurrences update their existing counts.
private const val MAX_STORE_ISSUES = 64

// Reject identities above a 16 KiB charge before creating a durable writer session.
private const val MAX_IDENTITY_BYTES = 16L * 1_024

private class StoreAppendCharge(snapshot: PerfAggregateSnapshot, writerAvailable: Boolean) {
    val bytes: Long?
    val rejection: String?

    init {
        if (!writerAvailable) {
            bytes = null
            rejection = "writer_unavailable"
        } else {
            val charge = PerfHistoryFormat.estimate(snapshot)
            if (charge > MAX_PENDING_BYTES) {
                bytes = null
                rejection = "serialization_size"
            } else {
                bytes = charge
                rejection = null
            }
        }
    }
}

// why: slow storage cannot hold a store closed on its own longer than this.
private const val AGGREGATE_CLOSE_SETTLE_MS = 5_000L
