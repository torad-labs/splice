package splice.usage.sources.observability

import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfObservation
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.sources.PerfLineReader
import splice.usage.sources.observability.cursor.PERF_CURSOR_MAX_LINE_BYTES
import splice.usage.sources.observability.cursor.PerfReadIssue
import splice.usage.sources.observability.cursor.PerfReadRefusal

/**
 * Bounded exact facts for summaries; callers use the event cursor when the returned work limit is reached.
 * Dedup/conflicts precede event-time filtering, over the same events a streamed read compares.
 */
internal class PerfEvidenceReadScan(
    private val query: PerfEvidenceQuery,
    private val population: PerfEvidencePopulation,
) {
    val observations = ArrayList<PerfObservation>()
    val issues = ArrayList<PerfIssue>()
    var retainedBytes = EVIDENCE_READ_OVERHEAD
        private set
    var scannedRows = 0L
        private set
    private val seen = PerfEvidenceMemorySeen()

    fun scan() {
        population.segments.forEach(::read)
    }

    private fun read(segment: PerfEvidenceSegment) {
        val reader = PerfLineReader(segment.channel, 0L, segment.end, PERF_CURSOR_MAX_LINE_BYTES)
        var raw = reader.next()
        while (raw != null) {
            population.work.charge(raw.toByteArray(Charsets.UTF_8).size.toLong())
            if (reader.terminated) record(raw, segment.head) else issue("evidence_uncommitted_tail")
            raw = reader.next()
        }
    }

    private fun record(raw: String, head: String) {
        scannedRows++
        val value = PerfEvidenceCodec.decode(raw)
        if (value == null || value.scope.head != head) {
            issue("evidence_malformed")
        } else {
            accept(value, raw.length.toLong())
        }
    }

    private fun accept(value: PerfObservation, bytes: Long) {
        when (seen.add(PerfEvidenceCodec.identity(value), PerfEvidenceCodec.fingerprint(value))) {
            PerfEvidenceDuplicate.CONFLICT -> issue("evidence_duplicate_conflict")
            PerfEvidenceDuplicate.SAME -> Unit
            PerfEvidenceDuplicate.NEW -> if (PerfEvidenceCodec.matches(value, query)) retain(value, bytes)
        }
    }

    private fun retain(value: PerfObservation, bytes: Long) {
        val charge = PerfEvidenceCodec.charge(bytes)
        if (retainedBytes + charge > EVIDENCE_READ_OUTPUT) {
            throw PerfReadRefusal(
                PerfReadIssue.EVIDENCE_MEMORY_LIMIT,
            )
        }
        retainedBytes += charge
        observations += value
    }

    private fun issue(code: String) {
        val index = issues.indexOfFirst { it.code == code }
        if (index >= 0) {
            issues[index] = issues[index].copy(count = issues[index].count + 1)
        } else if (issues.size < MAX_EVIDENCE_ISSUES) {
            issues += PerfIssue(code, EVIDENCE_SOURCE)
        }
    }
}

// Leave 256 KiB of the retained result budget for coverage and issue metadata.
internal const val EVIDENCE_COVERAGE_BYTES = 256L * 1_024

internal const val EVIDENCE_READ_OUTPUT = 4L * 1_024 * 1_024 - EVIDENCE_COVERAGE_BYTES

// Charge 64 KiB for result collections and ownership before retaining observations.
internal const val EVIDENCE_READ_OVERHEAD = 64L * 1_024

// Keep sixty-four distinct scan issue codes, folding repeated occurrences into their existing counts.
private const val MAX_EVIDENCE_ISSUES = 64
