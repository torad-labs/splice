package splice.usage.sources.observability

import kotlinx.serialization.json.Json
import splice.core.perf.observation.PerfIssue
import splice.core.util.HandledFailures
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceProofFormat
import splice.head.perf.RequestEvidenceRetention
import splice.usage.sources.observability.cursor.PerfCursorInventory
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

    /** The retained segments that can hold an event from [sinceMs] on. */
    fun candidates(head: String?, sinceMs: Long): List<Path> = retained(head).filter { reaches(it, sinceMs) }

    fun resolve(fileName: String): Path = directory.resolve(fileName)

    /** Whether [path] can hold an event from [sinceMs] on: every event in it is older than its last write. */
    fun reaches(path: Path, sinceMs: Long): Boolean {
        val written = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()
        return RequestEvidenceFormat.eventsBefore(written) > sinceMs
    }

    private fun retained(head: String?): List<Path> {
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

    /** The time before which expiry has deleted events, or null when the writer has recorded none. */
    fun expiredBeforeMs(): Long? = retention().kept?.expiredBeforeWriteMs?.let(RequestEvidenceFormat::eventsBefore)

    fun issues(): List<PerfIssue> {
        val read = retention()
        return read.kept?.let(::retentionIssues) ?: listOf(PerfIssue(checkNotNull(read.issue), EVIDENCE_SOURCE))
    }

    private fun retention(): PerfRetentionRead {
        val path = directory.resolve(RequestEvidenceFormat.RETENTION_FILE)
        if (!Files.exists(path)) return PerfRetentionRead(issue = RETENTION_UNKNOWN)
        return try {
            val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_RETENTION_BYTES + 1) }
            if (bytes.size > MAX_RETENTION_BYTES) throw IOException("evidence retention metadata limit")
            PerfRetentionRead(Json.decodeFromString<RequestEvidenceRetention>(bytes.toString(Charsets.UTF_8)))
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("perf_evidence_inventory.retention_missing", failure)
            PerfRetentionRead(issue = RETENTION_UNKNOWN)
        } catch (failure: IOException) {
            HandledFailures.record("perf_evidence_inventory.retention_io", failure)
            PerfRetentionRead(issue = "evidence_retention_read_error")
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_evidence_inventory.retention_malformed", failure)
            PerfRetentionRead(issue = "evidence_retention_malformed")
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

/** The retention manifest, or why it could not be read. */
private data class PerfRetentionRead(val kept: RequestEvidenceRetention? = null, val issue: String? = null)

internal const val EVIDENCE_SOURCE = "request_evidence"
private const val RETENTION_UNKNOWN = "evidence_retention_unknown"

// Read at most 4 KiB of scalar retention counters before decoding the evidence-loss manifest.
private const val MAX_RETENTION_BYTES = 4_096
