package splice.usage.sources.observability

import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfSinkStatus
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.head.perf.RequestEvidenceFormat
import splice.usage.perf.history.PerfEvidenceCoverageProof
import splice.usage.perf.history.PerfEvidencePrefix
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.sources.PerfLineReader
import splice.usage.sources.observability.cursor.PERF_CURSOR_MAX_LINE_BYTES
import splice.usage.sources.observability.cursor.PerfCursorWork
import splice.usage.sources.observability.cursor.PerfReadIssue
import splice.usage.sources.observability.cursor.PerfReadRefusal
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The segments that can hold an event of one query's window. Each is checked against the proof once and then held
 * open, so every pass reads the same bytes even after expiry deletes the file.
 */
internal class PerfEvidencePopulation(
    private val query: PerfEvidenceQuery,
    private val inventory: PerfEvidenceInventory,
    proof: PerfEvidenceCoverageProof?,
    elapsed: ElapsedClock,
) : AutoCloseable {
    val work = PerfCursorWork(elapsed)

    /** The proof given, less what expired between its checkpoint and [open]. */
    var proof: PerfEvidenceCoverageProof? = proof
        private set
    private val held = ArrayList<PerfEvidenceSegment>()
    val segments: List<PerfEvidenceSegment> get() = held

    /** What the coverage of an answer from this population rests on. */
    val coverageBasis: String get() = if (proof == null) "unknown" else "committed_observations_as_of"

    /** Whether the writers lost or still hold events that no proof places outside this window. */
    fun lossUnplaced(sinks: List<PerfSinkStatus>): Boolean =
        proof == null && sinks.any { it.failed + it.dropped + it.pending > 0 }

    /**
     * What this population covers of the window, given what the scan [found] wrong with it, or null when that is
     * more metadata than an answer may carry. Anything the scan found leaves none of it certified.
     */
    fun coverage(found: List<PerfIssue>, sinks: List<PerfSinkStatus>): PerfCoverage? {
        val certified = proof?.coverage
        val observed = if (found.isEmpty()) certified?.observedMs ?: 0L else 0L
        val issues = (certified?.issues ?: inventory.issues()) + found
        val coverage = PerfCoverage(query.fromMs, query.untilMs, observed, issues.distinct(), sinks)
        return coverage.takeIf { PerfHistorySize.coverage(it) <= EVIDENCE_COVERAGE_BYTES }
    }

    /**
     * Hands each whole line of [segment] to [record], charged as work. Bytes after the last line end are a write that
     * was never finished, which [issue] is told of.
     */
    inline fun lines(segment: PerfEvidenceSegment, issue: (String) -> Unit, record: (String) -> Unit) {
        val reader = PerfLineReader(segment.channel, 0L, segment.end, PERF_CURSOR_MAX_LINE_BYTES)
        var raw = reader.next()
        while (raw != null) {
            work.charge(raw.toByteArray(Charsets.UTF_8).size.toLong())
            if (reader.terminated) record(raw) else issue("evidence_uncommitted_tail")
            raw = reader.next()
        }
    }

    fun open() {
        val certified = proof
        if (certified == null) {
            inventory.candidates(query.head, query.fromMs).forEach { hold(it, Files.size(it)) }
            return
        }
        val missing = certified.prefixes.filterNot(::certify)
        if (missing.isNotEmpty()) proof = PerfEvidenceIntervals.expired(certified, expiredBeforeMs(missing))
    }

    /**
     * The recorded expiry, when it can account for all of [missing]. Expiry only takes segments started before the
     * time it records, so one started later was deleted by hand.
     */
    private fun expiredBeforeMs(missing: List<PerfEvidencePrefix>): Long? =
        inventory.expiredBeforeMs()?.takeIf { before ->
            missing.all { checkNotNull(RequestEvidenceFormat.createdMs(it.fileName)) < before }
        }

    /** False when the segment is gone since the proof was written. */
    private fun certify(prefix: PerfEvidencePrefix): Boolean = try {
        val path = inventory.resolve(prefix.fileName)
        if (inventory.reaches(path, query.fromMs)) {
            // The file held is the file checked: one put at this path later is never read under this digest.
            val segment = hold(path, prefix.end)
            if (inventory.fingerprints.digest(segment.channel, prefix.end, work) != prefix.digest) {
                throw PerfReadRefusal(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_CHANGED)
            }
        }
        true
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("perf_evidence_population.segment_missing", failure)
        false
    }

    private fun hold(path: Path, end: Long): PerfEvidenceSegment {
        val head = RequestEvidenceFormat.headOf(path.fileName.toString())
            ?: throw PerfReadRefusal(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_INVALID)
        return PerfEvidenceSegment(head, FileChannel.open(path, StandardOpenOption.READ), end).also { held += it }
    }

    override fun close() {
        held.forEach { it.channel.close() }
    }
}

/** The first [end] bytes of one head's segment. */
internal data class PerfEvidenceSegment(val head: String, val channel: FileChannel, val end: Long)
