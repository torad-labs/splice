package splice.usage.sources.observability

import kotlinx.serialization.json.Json
import splice.core.perf.observation.PerfIssue
import splice.core.util.HandledFailures
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceProofFormat
import splice.head.perf.RequestEvidenceRetention
import splice.usage.perf.history.PerfEvidenceCoverageProof
import splice.usage.sources.observability.cursor.PerfCursorInventory
import splice.usage.sources.observability.cursor.PerfCursorSegment
import splice.usage.sources.observability.cursor.PerfCursorWork
import splice.usage.sources.observability.cursor.PerfReadIssue
import splice.usage.sources.observability.cursor.PerfReadRefusal
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Only the writer's format is authoritative for the head and the retained segment inventory. */
internal class PerfEvidenceInventory(private val directory: Path) {
    val fingerprints = PerfCursorInventory(directory.resolve("evidence"), null)

    fun candidates(head: String?): List<Path> {
        if (!Files.exists(directory)) return emptyList()
        return try {
            val files = Files.newDirectoryStream(directory).use { entries ->
                entries.asSequence().filter {
                    eligible(
                        it,
                        head,
                    )
                }.take(RequestEvidenceProofFormat.MAX_PROOF_PREFIXES + 1).toList()
            }
            if (files.size > RequestEvidenceProofFormat.MAX_PROOF_PREFIXES) {
                throw PerfReadRefusal(
                    PerfReadIssue.CURSOR_SEGMENT_LIMIT,
                )
            }
            files.sortedBy { it.fileName.toString() }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("perf_evidence_inventory.candidates_missing", failure)
            emptyList()
        }
    }

    fun certified(proof: PerfEvidenceCoverageProof, work: PerfCursorWork): List<Pair<Path, PerfCursorSegment>> =
        proof.prefixes.map { prefix ->
            if (RequestEvidenceFormat.headOf(
                    prefix.fileName,
                ) == null
            ) {
                throw PerfReadRefusal(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_INVALID)
            }
            val path = directory.resolve(prefix.fileName)
            if (!Files.isRegularFile(
                    path,
                    LinkOption.NOFOLLOW_LINKS,
                )
            ) {
                throw PerfReadRefusal(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_MISSING)
            }
            if (fingerprints.digest(
                    path,
                    prefix.end,
                    work,
                ) != prefix.digest
            ) {
                throw PerfReadRefusal(PerfReadIssue.EVIDENCE_PROOF_SEGMENT_CHANGED)
            }
            path to PerfCursorSegment(prefix.digest, prefix.fileName, null, prefix.end, prefix.digest)
        }

    fun issues(): List<PerfIssue> {
        val path = directory.resolve(RequestEvidenceFormat.RETENTION_FILE)
        if (!Files.exists(path)) return listOf(PerfIssue("evidence_retention_unknown", EVIDENCE_SOURCE))
        return try {
            val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_RETENTION_BYTES + 1) }
            if (bytes.size > MAX_RETENTION_BYTES) throw IOException("evidence retention metadata limit")
            retentionIssues(Json.decodeFromString<RequestEvidenceRetention>(bytes.toString(Charsets.UTF_8)))
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("perf_evidence_inventory.retention_missing", failure)
            listOf(PerfIssue("evidence_retention_unknown", EVIDENCE_SOURCE))
        } catch (failure: IOException) {
            HandledFailures.record("perf_evidence_inventory.retention_io", failure)
            listOf(PerfIssue("evidence_retention_read_error", EVIDENCE_SOURCE))
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_evidence_inventory.retention_malformed", failure)
            listOf(PerfIssue("evidence_retention_malformed", EVIDENCE_SOURCE))
        }
    }

    private fun retentionIssues(retention: RequestEvidenceRetention): List<PerfIssue> = buildList {
        if (!retention.lossAccountingComplete) {
            add(PerfIssue("evidence_prior_loss_unknown", EVIDENCE_SOURCE))
        }
        if (retention.expiredSegments > 0L) {
            add(PerfIssue("evidence_retention_expired", EVIDENCE_SOURCE, retention.expiredSegments))
        }
        if (retention.failedMaintenance > 0L) {
            add(PerfIssue("evidence_maintenance_failed", EVIDENCE_SOURCE, retention.failedMaintenance))
        }
    }

    private fun eligible(path: Path, head: String?): Boolean {
        val owner = RequestEvidenceFormat.headOf(path.fileName.toString()) ?: return false
        if (head != null && head != owner) return false
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("invalid evidence segment")
        return true
    }
}

internal const val EVIDENCE_SOURCE = "request_evidence"

// Read at most 4 KiB of scalar retention counters before decoding the evidence-loss manifest.
private const val MAX_RETENTION_BYTES = 4_096
