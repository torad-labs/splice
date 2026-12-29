package splice.usage.sources.observability

import splice.core.perf.observation.PerfIssue
import splice.core.util.HandledFailures
import splice.head.perf.RequestEvidenceFormat
import splice.usage.perf.history.PerfEvidenceCoverageProof
import splice.usage.perf.history.PerfEvidencePrefix
import splice.usage.perf.history.PerfEvidenceQuery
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
) : AutoCloseable {
    val work = PerfCursorWork()

    /** The proof given, less what expired between its checkpoint and [open]. */
    var proof: PerfEvidenceCoverageProof? = proof
        private set
    private val held = ArrayList<PerfEvidenceSegment>()
    val segments: List<PerfEvidenceSegment> get() = held

    /** How much of the window is certified, before anything the scan finds wrong. */
    val observedMs: Long get() = proof?.coverage?.observedMs ?: 0L

    fun issues(): List<PerfIssue> = proof?.coverage?.issues ?: inventory.issues()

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
