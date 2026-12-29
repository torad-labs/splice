package splice.usage.sources.observability

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfHistoryRead
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfObservationLimits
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
    private val issues = PerfHistoryIssues()
    private val retention = PerfHistoryRetention(files, issues)
    public val costs: PerfSourceCosts = PerfSourceCosts()
    private val reads = PerfHistoryReader(files, costs)
    private var closed = false
    private var durableUntil = 0L
    private var writable = false
    private var unflushedPages = 0

    init {
        var saved: PerfHistoryCheckpoint? = null
        try {
            saved = files.readCheckpoint()
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.read_checkpoint_io", failure)
            issues.add("checkpoint_read_error", 0L, clock())
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_aggregate_store.read_checkpoint_malformed", failure)
            issues.add("checkpoint_malformed", 0L, clock())
        }
        saved?.let {
            durableUntil = it.durableUntilMs
            issues.addAll(it.issues)
        }
        if (writer.uncertain() || saved?.clean == false) unsettled("checkpoint_uncertain")
    }

    /** Call once at daemon startup. Offline readers never acquire or dirty the writable session. */
    @Synchronized
    public fun openWriter(): Boolean {
        if (closed) return false
        if (writable) return true
        writable = try {
            require(PerfHistorySize.identity(identity) <= MAX_IDENTITY_BYTES) { "history identity size limit" }
            writer.open(clock())
            true
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.open_writer_io", failure)
            thisMinute("writer_open_failed")
            false
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_aggregate_store.open_writer_identity", failure)
            thisMinute("writer_identity_limit")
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
                        var durable = false
                        try {
                            durable = persist(frozen, minutePage)
                            durable
                        } finally {
                            // The producer holds the page until it is told, whatever ended the write.
                            onSettled.settle(durable)
                        }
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

    /** The page stays with its producer, which offers it again, so a refusal is no gap in history, and neither is a
     *  failed write: the sink counts it, and a minute that is never written reads as unobserved. */
    @Synchronized
    internal fun rejectCheckpoint(
        reason: String = "unclassified",
        requestedBytes: Long? = null,
        targetBytes: Long? = null,
        leasedBytes: Long? = null,
    ): Boolean {
        sink.reject(reason, requestedBytes, targetBytes, leasedBytes)
        return false
    }

    override fun read(fromMs: Long, untilMs: Long): PerfHistoryRead {
        require(fromMs >= 0 && untilMs > fromMs) { "history interval must be positive and ordered" }
        return reads.read(fromMs, untilMs, clock(), issues.list(), sink.status())
    }

    override fun status(): PerfSinkStatus = sink.status()

    @Synchronized
    internal fun reportUnflushedPages(count: Int) {
        if (count <= 0) return
        unflushedPages = count
        // The recorder holds no minute older than this, so no page of an older one can be waiting.
        val held = PerfObservationLimits.RETAINED_MINUTES * PERF_MINUTE_MS
        val until = PerfHistoryFormat.minute(clock()) + PERF_MINUTE_MS
        issues.add("checkpoint_pages_unflushed", until - held, until, count.toLong())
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
                files.checkpoint(PerfHistoryCheckpoint(identity, durableUntil, clean, issues.list()))
                if (clean) writer.clean()
            }
        } catch (failure: IOException) {
            HandledFailures.record("perf_aggregate_store.close_checkpoint", failure)
            unsettled("close_checkpoint_failed")
        } finally {
            writer.close()
        }
    }

    private fun persist(snapshot: PerfAggregateSnapshot, minutePage: Boolean): Boolean = try {
        files.lock().use {
            retention.maintain(clock())
            val cutoff = PerfHistoryFormat.hour(clock() - PERF_DAY_MS)
            // A page also brings what the recorder lost from other minutes, which get no page of their own any more.
            val (own, lost) = snapshot.coverage.issues.partition { it.overlaps(snapshot.fromMs, snapshot.untilMs) }
            val kept = snapshot.copy(coverage = snapshot.coverage.copy(issues = own))
            kept.points.groupBy { PerfHistoryFormat.minute(it.fromMs) }.forEach { (minute, points) ->
                writeRetained(kept, minute, points, cutoff)
            }
            if (!minutePage && snapshot.untilMs < durableUntil) {
                issues.add("clock_or_checkpoint_reordered", snapshot.fromMs, snapshot.untilMs)
            }
            durableUntil = maxOf(durableUntil, snapshot.untilMs)
            issues.addAll(lost)
            retention.maintain(clock())
            files.checkpoint(PerfHistoryCheckpoint(identity, durableUntil, issues = issues.list()))
            costs.disk(files.inventory().sumOf { it.bytes })
        }
        true
    } catch (failure: IOException) {
        HandledFailures.record("perf_aggregate_store.persist_io", failure)
        false
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("perf_aggregate_store.persist_malformed", failure)
        false
    }

    private fun writeRetained(
        snapshot: PerfAggregateSnapshot,
        minute: Long,
        points: List<PerfAggregatePoint>,
        cutoff: Long,
    ) {
        if (minute < cutoff || files.sealedHour(minute)) {
            issues.add("late_checkpoint_expired", minute, minute + PERF_MINUTE_MS)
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
        retention.reserve(clock())
        files.write(
            PerfHistoryFile(
                resolutionMs = PERF_MINUTE_MS,
                fromMs = minute,
                snapshots = previous.values.toList(),
                revisions = revisions,
            ),
        )
    }

    /** From the last written minute, which its writer may still have been adding to, until now. */
    private fun unsettled(code: String) {
        issues.add(code, PerfHistoryFormat.minute(durableUntil - 1), maxOf(clock(), durableUntil))
    }

    private fun thisMinute(code: String) {
        val minute = PerfHistoryFormat.minute(clock())
        issues.add(code, minute, minute + PERF_MINUTE_MS)
    }
}

// Admit at most 4 MiB for a pending history snapshot so asynchronous persistence cannot retain arbitrary producer state.
private const val MAX_PENDING_BYTES = 4L * 1_024 * 1_024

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
