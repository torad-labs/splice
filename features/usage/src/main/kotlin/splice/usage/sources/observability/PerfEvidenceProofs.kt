package splice.usage.sources.observability

import splice.core.util.HandledFailures
import splice.usage.perf.history.PerfEvidenceCoverageProof
import splice.usage.perf.history.PerfEvidenceCoverageSource
import splice.usage.perf.history.PerfEvidenceQuery
import java.io.IOException

/** The collection proof of one query, or the code that says why there is none. */
internal data class PerfEvidenceProofRead(val proof: PerfEvidenceCoverageProof?, val issue: String?)

/** Looks proofs up for one kind of read, whose failures are recorded under [operation]. */
internal class PerfEvidenceProofs(private val coverage: PerfEvidenceCoverageSource, private val operation: String) {
    fun read(query: PerfEvidenceQuery): PerfEvidenceProofRead = try {
        val proof = coverage.proof(query)
        PerfEvidenceProofRead(proof, if (proof == null) "evidence_coverage_unknown" else null)
    } catch (failure: IOException) {
        HandledFailures.record("$operation.read_proof_io", failure)
        PerfEvidenceProofRead(null, "evidence_proof_read_error")
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("$operation.read_proof_malformed", failure)
        PerfEvidenceProofRead(null, "evidence_proof_malformed")
    }
}
