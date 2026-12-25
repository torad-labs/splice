package splice.usage.sources.observability

import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIssue
import splice.core.util.HandledFailures
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceProof
import splice.head.perf.RequestEvidenceProofFormat
import splice.usage.perf.history.PerfCoveredSpan
import splice.usage.perf.history.PerfEvidenceCoverageProof
import splice.usage.perf.history.PerfEvidenceCoverageSource
import splice.usage.perf.history.PerfEvidencePrefix
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.sources.observability.cursor.PerfReadIssue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Reads a bounded producer ledger; event extents and aggregate uptime are never coverage inputs. */
internal class PerfEvidenceCoverageFileSource(private val directory: Path) : PerfEvidenceCoverageSource {
    override fun proof(query: PerfEvidenceQuery): PerfEvidenceCoverageProof? {
        val proof = load() ?: return null
        val prefixes = proof.prefixes.filter {
            query.head == null || RequestEvidenceFormat.headOf(it.fileName) == query.head
        }.map { PerfEvidencePrefix(it.fileName, it.end, it.digest) }
        return PerfEvidenceIntervals.certify(query, proof, prefixes)
    }

    override fun horizon(head: String?): Long? {
        val proof = load() ?: return null
        val heads = head?.let(::listOf) ?: proof.heads
        val ends = heads.map { name ->
            proof.intervals.filter { it.head == name }.maxOfOrNull { it.untilMs } ?: return null
        }
        return ends.minOrNull()
    }

    private fun load(): RequestEvidenceProof? {
        val file = directory.resolve(RequestEvidenceProofFormat.COVERAGE_FILE)
        if (!Files.exists(file)) return null
        val bytes = try {
            Files.newInputStream(file).use {
                it.readNBytes(RequestEvidenceProofFormat.MAX_BYTES + 1)
            }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("perf_evidence_coverage.load_missing", failure)
            return null
        }
        if (bytes.size > RequestEvidenceProofFormat.MAX_BYTES) throw IOException("evidence_proof_limit")
        val proof = RequestEvidenceProofFormat.decode(bytes)
        validate(proof)
        return proof
    }

    private fun validate(proof: RequestEvidenceProof) {
        require(proof.schemaVersion == 1 && proof.asOfMs >= 0L)
        require(proof.heads.size in 1..RequestEvidenceProofFormat.MAX_HEADS)
        require(proof.heads.distinct().size == proof.heads.size && proof.heads.all(evidenceHeadPattern::matches))
        require(proof.intervals.size <= RequestEvidenceProofFormat.MAX_INTERVALS)
        require(proof.lossEpochs.keys.all { it in proof.heads } && proof.retentionEpochs.keys.all { it in proof.heads })
        require(
            proof.prefixes.size <= RequestEvidenceProofFormat.MAX_PROOF_PREFIXES && proof.prefixes.sumOf {
                it.end
            } <= MAX_EVIDENCE_BYTES,
        )
        require(proof.prefixes.map { it.fileName }.distinct().size == proof.prefixes.size)
        intervals(proof)
        prefixes(proof)
    }

    private fun intervals(proof: RequestEvidenceProof) {
        proof.intervals.forEach {
            require(it.head in proof.heads && it.bootId.length <= RequestEvidenceProofFormat.MAX_PROOF_BOOT_CHARS)
            require(it.fromMs >= 0 && it.untilMs in it.fromMs..proof.asOfMs)
        }
    }

    private fun prefixes(proof: RequestEvidenceProof) {
        proof.prefixes.forEach {
            val head = RequestEvidenceFormat.headOf(it.fileName)
            require(head != null && head in proof.heads && it.end in 0..MAX_EVIDENCE_BYTES)
            require(digestPattern.matches(it.digest))
        }
    }
}

internal object PerfEvidenceIntervals {
    fun certify(
        query: PerfEvidenceQuery,
        proof: RequestEvidenceProof,
        prefixes: List<PerfEvidencePrefix>,
    ): PerfEvidenceCoverageProof {
        val heads = query.head?.let(::listOf) ?: proof.heads
        var collected = listOf(PerfCoveredSpan(query.fromMs, minOf(query.untilMs, proof.asOfMs)))
        for (head in heads) {
            val intervals = proof.intervals.filter { it.head == head }
                .map { PerfCoveredSpan(it.fromMs, it.untilMs) }.sortedBy { it.fromMs }
            collected = intersect(collected, union(intervals))
        }
        val scopeKnown = query.head != null || proof.scopeComplete
        val covered = if (scopeKnown) collected else emptyList()
        val observed = observedMs(covered)
        val issues = if (observed < query.untilMs - query.fromMs) {
            gapIssues(query, proof, heads, scopeKnown)
        } else {
            emptyList()
        }
        val coverage = PerfCoverage(query.fromMs, query.untilMs, observed, issues)
        return PerfEvidenceCoverageProof(coverage, proof.asOfMs, prefixes, covered)
    }

    /**
     * [proof] once segments it names are gone. Expiry deleted no event from [beforeMs] on, so what is covered after it
     * still is. Null means that no recorded expiry accounts for them: files were deleted by hand, and nothing is
     * known to be whole.
     */
    fun expired(proof: PerfEvidenceCoverageProof, beforeMs: Long?): PerfEvidenceCoverageProof {
        val kept = PerfCoveredSpan(beforeMs ?: Long.MAX_VALUE, Long.MAX_VALUE)
        val covered = intersect(proof.covered, listOf(kept))
        if (covered == proof.covered) return proof
        val missing = PerfIssue(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_MISSING.code, EVIDENCE_SOURCE)
        val coverage = proof.coverage.copy(observedMs = observedMs(covered), issues = proof.coverage.issues + missing)
        return proof.copy(coverage = coverage, covered = covered)
    }

    private fun observedMs(spans: List<PerfCoveredSpan>): Long = spans.sumOf { it.untilMs - it.fromMs }

    private fun gapIssues(
        query: PerfEvidenceQuery,
        proof: RequestEvidenceProof,
        heads: List<String>,
        scopeKnown: Boolean,
    ): List<PerfIssue> =
        buildList {
            add(PerfIssue("evidence_coverage_gap", EVIDENCE_SOURCE))
            if (!scopeKnown) add(PerfIssue("evidence_head_scope_incomplete", EVIDENCE_SOURCE))
            if (heads.any { (proof.lossEpochs[it] ?: 0L) > 0L }) {
                add(
                    PerfIssue("evidence_collection_loss", EVIDENCE_SOURCE),
                )
            }
            if (heads.any { (proof.retentionEpochs[it] ?: 0L) > 0L }) {
                add(
                    PerfIssue("evidence_retention_expired", EVIDENCE_SOURCE),
                )
            }
            if (query.untilMs > proof.asOfMs) add(PerfIssue("evidence_pending_checkpoint", EVIDENCE_SOURCE))
        }

    private fun union(values: List<PerfCoveredSpan>): List<PerfCoveredSpan> {
        val result = ArrayList<PerfCoveredSpan>()
        for (value in values) {
            val previous = result.lastOrNull()
            if (previous != null && value.fromMs <= previous.untilMs) {
                result[result.lastIndex] = PerfCoveredSpan(previous.fromMs, maxOf(previous.untilMs, value.untilMs))
            } else {
                result += value
            }
        }
        return result
    }

    /** Only stretches of positive length come out. */
    private fun intersect(left: List<PerfCoveredSpan>, right: List<PerfCoveredSpan>): List<PerfCoveredSpan> {
        val result = ArrayList<PerfCoveredSpan>()
        for (a in left) {
            for (b in right) {
                val from = maxOf(a.fromMs, b.fromMs)
                val until = minOf(a.untilMs, b.untilMs)
                if (until > from) result += PerfCoveredSpan(from, until)
            }
        }
        return result
    }
}

private val digestPattern = Regex("[0-9a-f]{64}")

// Reject proof prefixes whose combined extents exceed the producer's 64 MiB retained-evidence contract.
private const val MAX_EVIDENCE_BYTES = 64L * 1_024 * 1_024
