package splice.usage.perf.history

import splice.core.perf.observation.PerfCoverage

/** Producer receipt, including the exact retained bytes to which collection coverage applies. */
internal data class PerfEvidenceCoverageProof(
    val coverage: PerfCoverage,
    val asOfMs: Long,
    val prefixes: List<PerfEvidencePrefix>,
    /** The stretches [coverage] counts as observed, oldest first. */
    val covered: List<PerfCoveredSpan>,
)

internal data class PerfCoveredSpan(val fromMs: Long, val untilMs: Long)

internal data class PerfEvidencePrefix(val fileName: String, val end: Long, val digest: String)

/** Called inside the source's work reservation. Null preserves unknown collection coverage. */
internal fun interface PerfEvidenceCoverageSource {
    public fun proof(query: PerfEvidenceQuery): PerfEvidenceCoverageProof?
    public fun horizon(head: String? = null): Long? = null
}
