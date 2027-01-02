package splice.usage.sources.observability

import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIssue
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.history.PerfEvidenceCoverageSource
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.perf.history.PerfEvidenceReceipt
import splice.usage.perf.history.PerfEvidenceSinkSource
import splice.usage.perf.history.PerfObservationConsumer
import splice.usage.sources.observability.cursor.PERF_CURSOR_DISK_BYTES
import splice.usage.sources.observability.cursor.PerfCursorFiles
import splice.usage.sources.observability.cursor.PerfReadIssue
import splice.usage.sources.observability.cursor.PerfReadRefusal
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

internal class PerfEvidenceStreamSource(
    private val directory: Path,
    private val clock: WallClock,
    private val sinks: PerfEvidenceSinkSource?,
    coverage: PerfEvidenceCoverageSource,
    private val costs: PerfSourceCosts,
    private val elapsed: ElapsedClock,
) {
    private val proofs = PerfEvidenceProofs(coverage, "perf_evidence_stream")
    private val inventory = PerfEvidenceInventory(directory)
    private val files = PerfCursorFiles(directory.resolveSibling("${directory.fileName}-cursors"))

    fun consume(query: PerfEvidenceQuery, consumer: PerfObservationConsumer): PerfEvidenceReceipt {
        val lease = PerfWorkBudget.acquire(
            EVIDENCE_STREAM_RESERVE_BYTES,
            PerfWorkBudget.Kind.EVIDENCE_READ,
        ) ?: return unavailable(query, "evidence_memory_busy")
        val started = elapsed()
        var population: PerfEvidencePopulation? = null
        var scan: PerfEvidenceStreamScan? = null
        var retained = false
        costs.begin(true)
        return try {
            val settled = AsyncFileIo.awaitDirectory(directory)
            val read = proofs.read(query)
            val segments = PerfEvidencePopulation(query, inventory, read.proof, elapsed)
            population = segments
            val scanned = PerfEvidenceStreamScan(query, segments, consumer)
            scan = scanned
            read.issue?.let(scanned::issue)
            if (!settled && read.proof == null) scanned.issue("evidence_pending_write")
            scan(segments, scanned)
            val result = result(query, segments, scanned)
            lease.retain(result, PerfHistorySize.coverage(result.coverage) + RECEIPT_OVERHEAD)
            retained = true
            result
        } finally {
            if (!retained) lease.close()
            population?.close()
            costs.end(
                scan?.scannedRows ?: 0L,
                population?.work?.bytes ?: 0L,
                (elapsed() - started).coerceAtLeast(0L),
            )
        }
    }

    private fun scan(population: PerfEvidencePopulation, scan: PerfEvidenceStreamScan) {
        try {
            population.open()
            if (!diskScan(scan)) {
                val lease = PerfWorkBudget.acquire(EVIDENCE_MEMORY_DEDUP_BYTES, PerfWorkBudget.Kind.EVIDENCE_READ)
                    ?: throw PerfReadRefusal(PerfReadIssue.EVIDENCE_MEMORY_LIMIT)
                lease.use {
                    repeat(scan.partitions) { scan.scan(PerfEvidenceMemorySeen(), it) }
                }
            }
        } catch (failure: PerfReadRefusal) {
            scan.issue(failure.issue.code)
        } catch (failure: IOException) {
            HandledFailures.record("perf_evidence_stream.scan_io", failure)
            scan.issue("evidence_read_error")
        }
    }

    private fun diskScan(scan: PerfEvidenceStreamScan): Boolean {
        val lock = try {
            files.lock()
        } catch (failure: IOException) {
            HandledFailures.record("perf_evidence_stream.lock_cursor_dir", failure)
            return false
        }
        return lock.use {
            // Only scratch preparation may choose the bounded memory owner. No evidence callback ran yet.
            val seen = try {
                val available = PERF_CURSOR_DISK_BYTES - files.prune(clock(), reserveFiles = 1)
                if (available < EVIDENCE_DEDUP_BYTES + EVIDENCE_COVERAGE_BYTES) {
                    throw PerfReadRefusal(PerfReadIssue.CURSOR_DISK_LIMIT)
                }
                files.evidenceIds(UUID.randomUUID().toString())
            } catch (failure: IOException) {
                HandledFailures.record("perf_evidence_stream.prepare_dedup", failure)
                return false
            }
            // Record, work-limit and cleanup failures propagate; retrying would duplicate consumer callbacks.
            seen.use { scan.scan(it) }
            for (partition in 1 until scan.partitions) {
                files.evidenceIds(UUID.randomUUID().toString()).use { scan.scan(it, partition) }
            }
            true
        }
    }

    private fun result(
        query: PerfEvidenceQuery,
        population: PerfEvidencePopulation,
        scan: PerfEvidenceStreamScan,
    ): PerfEvidenceReceipt {
        val statuses = sinks?.statuses().orEmpty()
        if (population.lossUnplaced(statuses)) scan.issue("evidence_sink_loss_or_pending")
        val coverage = population.coverage(scan.issues, statuses)
            ?: return unavailable(query, "evidence_metadata_limit")
        return PerfEvidenceReceipt(
            coverage,
            population.proof?.asOfMs ?: clock(),
            population.proof != null && coverage.issues.isEmpty(),
            population.coverageBasis,
        )
    }

    private fun unavailable(query: PerfEvidenceQuery, code: String): PerfEvidenceReceipt {
        costs.refused()
        return PerfEvidenceReceipt(
            PerfCoverage(query.fromMs, query.untilMs, 0, listOf(PerfIssue(code, EVIDENCE_SOURCE))),
            clock(),
            false,
        )
    }
}

// Reserve 3 MiB for proof validation and streaming decode without retaining the complete observation history.
private const val EVIDENCE_STREAM_RESERVE_BYTES = 3L * 1_024 * 1_024

// Charge 4 KiB beyond coverage for the streaming receipt and its ownership bookkeeping.
private const val RECEIPT_OVERHEAD = 4_096L
