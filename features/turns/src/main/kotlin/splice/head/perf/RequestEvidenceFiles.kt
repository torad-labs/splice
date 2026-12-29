package splice.head.perf

import kotlinx.serialization.json.Json
import splice.core.perf.HISTORY_DEFAULT_DAYS
import splice.core.perf.HistoryWindow
import splice.core.perf.KeptHistory
import splice.core.util.ElapsedClock
import splice.core.util.JsonWire
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.FileIoSink
import splice.storage.io.FileIoWrite
import splice.storage.io.JsonlSink
import splice.storage.io.PerfWorkBudget
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/** One daemon-owned directory and disk cap shared by every head. All filesystem work runs on its file lane. */
public class RequestEvidenceFiles(
    directory: Path,
    private val kept: KeptHistory = KeptHistory { HistoryWindow(HISTORY_DEFAULT_DAYS) },
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val maxBytes: Long = EVIDENCE_DISK_BYTES,
    elapsed: ElapsedClock = ElapsedClock { MonoClock.nowMs() },
) : AutoCloseable {
    private val directory = directory.toAbsolutePath().normalize()
    internal val lane: Path = this.directory.resolve("request-evidence-lane")
    private val admission = Any()
    private val coverage = RequestEvidenceCoverage(this.directory, clock, elapsed)
    public val coverageSink: FileIoSink = FileIoSink("request_evidence_coverage", clock)
    private val segments = RequestEvidenceSegments(this.directory)
    private val current = LinkedHashMap<String, Path>()
    private var retention: RequestEvidenceRetention? = null

    // Guarded by [admission].
    private var closed = false

    // Writes the file lane accepted and has not finished. Guarded by [admission].
    private var outstanding = 0
    private val retentionWriter = RequestEvidenceRetentionWriter(
        this.directory.resolve(RequestEvidenceFormat.RETENTION_FILE),
        EVIDENCE_MANIFEST_BYTES,
    )

    init {
        require(maxBytes >= MIN_EVIDENCE_BYTES)
    }

    public fun forHead(head: String): RequestEvidenceStore {
        require(head.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")))
        return RequestEvidenceStore(this, head, clock)
    }

    public fun startCoverage(head: String, bootId: String): Boolean = synchronized(admission) {
        require(head.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")))
        maxBytes >= RequestEvidenceProofFormat.MAX_BYTES + MIN_EVIDENCE_BYTES && coverage.start(head, bootId)
    }

    public fun checkpointCoverage(): Boolean = synchronized(admission) {
        if (!coverage.enabled()) return false
        val lease = PerfWorkBudget.acquire(COVERAGE_WORK_BYTES, PerfWorkBudget.Kind.EVIDENCE_COVERAGE)
            ?: return false.also { coverageSink.reject() }
        val until = coverage.boundary()
        val queued = queue(coverageSink) {
            lease.use {
                SecureFile.ownerOnlyDirectory(
                    directory,
                )?.let { throw IOException("request evidence directory is not private") }
                segments.refresh()
                coverage.commit(until, segments.files)
                true
            }
        }
        if (!queued) lease.close()
        queued
    }

    public fun stopCoverage(head: String): Boolean = synchronized(admission) {
        coverage.stop(head)
        checkpointCoverage()
    }

    public fun faultCoverage(head: String? = null): Unit = synchronized(admission) { coverage.fault(head) }

    /** #523: nothing is admitted once the store is closed. A daemon that handed over to the next one still finishes
     *  the answers it was in the middle of, and the files, their manifest and the coverage lock are the next daemon's
     *  from the hand-over on: a line written here would be one its manifest does not know. */
    internal fun admit(record: RequestEvidenceAdmission): Boolean =
        synchronized(admission) { closed || record.record() }

    internal fun submit(head: String, sink: FileIoSink, write: FileIoWrite): Boolean = synchronized(admission) {
        val queued = queue(sink) {
            var success = false
            try {
                success = write.write()
                success
            } finally {
                if (!success) coverage.fault(head)
            }
        }
        if (!queued) coverage.fault(head)
        queued
    }

    override fun close(): Unit = close(EVIDENCE_CLOSE_SETTLE_MS)

    /** Waits [settleMs] for the queued writes. When they take longer, the last of them lets the coverage lock go. */
    public fun close(settleMs: Long) {
        synchronized(admission) { closed = true }
        AsyncFileIo.awaitDirectory(directory, settleMs)
        synchronized(admission) { release() }
    }

    /** Queues [write] on the file lane, under [admission]. Once the store is closed, the last such write to finish
     *  lets the coverage lock go itself: a task queued for that is one more a full lane refuses, and then nothing is
     *  left to let it go. */
    private fun queue(sink: FileIoSink, write: FileIoWrite): Boolean {
        val queued = AsyncFileIo.submitFor(lane, sink) {
            try {
                write.write()
            } finally {
                synchronized(admission) {
                    outstanding--
                    release()
                }
            }
        }
        if (queued) outstanding++
        return queued
    }

    /** Lets the coverage lock go when the store is closed and no accepted write is left to use it. Under [admission]. */
    private fun release() {
        if (closed && outstanding == 0) coverage.close()
    }

    @Synchronized
    internal fun append(head: String, line: String) {
        SecureFile.ownerOnlyDirectory(directory)?.let { throw IOException("request evidence directory is not private") }
        val size = JsonWire.byteSize(line) + 1L
        if (size > maxBytes - metadataBytes) throw IOException("request evidence exceeds disk budget")
        if (!continues(head, size)) {
            // A new segment counts against the segment bound, so what the folder holds now is listed first.
            current.remove(head)
            segments.refresh()
        }
        restoreRetention()
        expire(head, size)
        val file = current.getOrPut(head) {
            directory.resolve("evidence-$head-${clock().coerceAtLeast(0)}-${UUID.randomUUID()}.jsonl")
        }
        JsonlSink.appendLine(file, line, maxBytes = Long.MAX_VALUE, force = JsonlSink.PAGE_CACHE_FORCE)
        segments.wrote(file)
        coverage.appended(file, line)
        saveRetention()
    }

    /** Whether [head]'s segment is still there with room for [bytes] more. */
    private fun continues(head: String, bytes: Long): Boolean {
        val file = current[head] ?: return false
        val limit = minOf(EVIDENCE_SEGMENT_BYTES, maxBytes - metadataBytes)
        return Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) + bytes <= limit
    }

    /** Makes room for [incoming] bytes of [head], the segment written longest ago first. Only a line that starts a
     *  segment needs room for one more of them. */
    private fun expire(head: String, incoming: Long) {
        while (true) {
            val started = if (head in current) 0 else 1
            val segment = segments.oldest?.takeIf { expires(it, incoming, started) } ?: return
            val previous = checkNotNull(retention)
            retention = previous.copy(
                expiredSegments = previous.expiredSegments + 1,
                expiredBeforeWriteMs = maxOf(previous.expiredBeforeWriteMs ?: 0L, segment.modifiedMs),
            )
            coverage.retired(segment.file, RequestEvidenceFormat.eventsBefore(segment.modifiedMs))
            // Publish expiry before deleting data, so even a crash cannot make missing evidence look complete.
            saveRetention()
            segments.delete(segment.file)
            current.entries.removeIf { it.value == segment.file }
        }
    }

    private fun expires(segment: EvidenceSegment, incoming: Long, started: Int): Boolean {
        val cutoff = kept.now().cutoffMs(clock())
        val old = cutoff != null && segment.modifiedMs < cutoff
        val fits = segments.bytes + incoming <= maxBytes - metadataBytes &&
            segments.count + started <= RequestEvidenceProofFormat.MAX_PROOF_PREFIXES
        return old || !fits
    }

    private fun restoreRetention() {
        if (retention != null) return
        val path = directory.resolve(RequestEvidenceFormat.RETENTION_FILE)
        retention = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > EVIDENCE_MANIFEST_BYTES) {
                throw IOException("invalid request evidence retention metadata")
            }
            Json.decodeFromString<RequestEvidenceRetention>(Files.readString(path))
        } else {
            RequestEvidenceRetention(failedMaintenance = if (segments.count == 0) 0L else 1L)
        }
    }

    private val metadataBytes: Long
        get() = EVIDENCE_MANIFEST_BYTES +
            if (coverage.enabled() || Files.exists(directory.resolve(RequestEvidenceProofFormat.COVERAGE_FILE))) {
                RequestEvidenceProofFormat.MAX_BYTES.toLong()
            } else {
                0L
            }

    private fun saveRetention() {
        retentionWriter.write(checkNotNull(retention))
    }
}

// Share a 64 MiB retained-evidence disk cap across all heads instead of allocating that allowance per head.
private const val EVIDENCE_DISK_BYTES = 64L * 1_024 * 1_024

// Roll evidence at 1 MiB so retention can reclaim small segments without rewriting live journals.
private const val EVIDENCE_SEGMENT_BYTES = 1_024L * 1_024

// Reserve 4 KiB for scalar retention metadata when calculating space available for event segments.
private const val EVIDENCE_MANIFEST_BYTES = 4_096L

// Require 8 KiB of evidence capacity beyond metadata before admitting a writable evidence store.
private const val MIN_EVIDENCE_BYTES = 8_192L

// Reserve 1 MiB while encoding and publishing coverage so checkpoint work competes within the shared work budget.
private const val COVERAGE_WORK_BYTES = 1L * 1_024 * 1_024

// why: slow storage cannot hold a store closed on its own longer than this.
private const val EVIDENCE_CLOSE_SETTLE_MS = 5_000L
