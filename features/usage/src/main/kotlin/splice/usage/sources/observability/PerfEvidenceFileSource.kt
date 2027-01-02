package splice.usage.sources.observability

import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIssue
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.history.PerfEvidenceCoverageSource
import splice.usage.perf.history.PerfEvidenceCursorRequest
import splice.usage.perf.history.PerfEvidenceCursorSource
import splice.usage.perf.history.PerfEvidencePage
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.perf.history.PerfEvidenceRead
import splice.usage.perf.history.PerfEvidenceReceipt
import splice.usage.perf.history.PerfEvidenceSinkSource
import splice.usage.perf.history.PerfObservationConsumer
import splice.usage.sources.observability.cursor.PerfEvidenceCursors
import splice.usage.sources.observability.cursor.PerfReadRefusal
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.Semaphore

internal class PerfEvidenceFileSource(
    private val directory: Path,
    private val clock: WallClock,
    private val sinks: PerfEvidenceSinkSource? = null,
    coverage: PerfEvidenceCoverageSource? = null,
    private val elapsed: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) : PerfEvidenceCursorSource {
    public val costs: PerfSourceCosts = PerfSourceCosts()
    private val coverage = coverage ?: PerfEvidenceCoverageFileSource(directory)
    private val proofs = PerfEvidenceProofs(this.coverage, "perf_evidence_source")
    private val inventory = PerfEvidenceInventory(directory)
    private val cursors = PerfEvidenceCursors(directory, clock, costs, elapsed)
    private val reading = Semaphore(1)

    override fun page(request: PerfEvidenceCursorRequest): PerfEvidencePage = cursors.page(request)

    override fun consume(query: PerfEvidenceQuery, consumer: PerfObservationConsumer): PerfEvidenceReceipt {
        require(query.fromMs >= 0 && query.untilMs > query.fromMs) { "invalid evidence interval" }
        val head = query.head
        require(head == null || evidenceHeadPattern.matches(head)) { "invalid evidence head" }
        if (!reading.tryAcquire()) {
            return PerfEvidenceReceipt(
                PerfCoverage(query.fromMs, query.untilMs, 0, listOf(PerfIssue("evidence_query_busy", EVIDENCE_SOURCE))),
                clock(),
                false,
            )
        }
        return try {
            PerfEvidenceStreamSource(directory, clock, sinks, coverage, costs, elapsed).consume(query, consumer)
        } finally {
            reading.release()
        }
    }

    override fun settledUntilMs(head: String?): Long? {
        require(head == null || evidenceHeadPattern.matches(head)) { "invalid evidence head" }
        val lease = PerfWorkBudget.acquire(HORIZON_BYTES, PerfWorkBudget.Kind.EVIDENCE_READ) ?: return null
        return lease.use {
            try {
                coverage.horizon(head)
            } catch (failure: IOException) {
                HandledFailures.record("perf_evidence_source.settled_until_io", failure)
                null
            } catch (failure: IllegalArgumentException) {
                HandledFailures.record("perf_evidence_source.settled_until_invalid", failure)
                null
            }
        }
    }

    override fun read(query: PerfEvidenceQuery): PerfEvidenceRead {
        require(query.fromMs >= 0 && query.untilMs > query.fromMs) { "invalid evidence interval" }
        val head = query.head
        require(head == null || evidenceHeadPattern.matches(head)) { "invalid evidence head" }
        if (!reading.tryAcquire()) return unavailable(query, "evidence_query_busy")
        return try {
            admitted(query)
        } finally {
            reading.release()
        }
    }

    private fun admitted(query: PerfEvidenceQuery): PerfEvidenceRead {
        val lease = PerfWorkBudget.acquire(EVIDENCE_READ_RESERVE, PerfWorkBudget.Kind.EVIDENCE_READ)
            ?: return unavailable(query, "evidence_memory_busy")
        return readHeld(query, lease)
    }

    private fun readHeld(query: PerfEvidenceQuery, lease: PerfWorkBudget.Lease): PerfEvidenceRead {
        val started = elapsed()
        var population: PerfEvidencePopulation? = null
        var scanned: PerfEvidenceReadScan? = null
        costs.begin(true)
        var retained = false
        return try {
            val settled = AsyncFileIo.awaitDirectory(directory)
            val receipt = proofs.read(query)
            val segments = PerfEvidencePopulation(query, inventory, receipt.proof, elapsed)
            population = segments
            val scan = PerfEvidenceReadScan(query, segments)
            scanned = scan
            receipt.issue?.let { scan.issues += PerfIssue(it, EVIDENCE_SOURCE) }
            val asOf = receipt.proof?.asOfMs ?: clock()
            if (!settled && receipt.proof == null) scan.issues += PerfIssue("evidence_pending_write", EVIDENCE_SOURCE)
            scan(segments, scan)
            val result = result(query, segments, scan, asOf)
            lease.retain(result, scan.retainedBytes + PerfHistorySize.coverage(result.coverage))
            retained = true
            result
        } finally {
            if (!retained) lease.close()
            population?.close()
            costs.end(
                scanned?.scannedRows ?: 0L,
                population?.work?.bytes ?: 0L,
                (elapsed() - started).coerceAtLeast(0L),
            )
        }
    }

    private fun result(
        query: PerfEvidenceQuery,
        population: PerfEvidencePopulation,
        scan: PerfEvidenceReadScan,
        asOf: Long,
    ): PerfEvidenceRead {
        val statuses = sinks?.statuses().orEmpty()
        if (population.lossUnplaced(statuses)) {
            scan.issues += PerfIssue("evidence_sink_loss_or_pending", EVIDENCE_SOURCE)
        }
        val coverage = population.coverage(scan.issues, statuses)
            ?: return unavailable(query, "evidence_metadata_limit")
        return PerfEvidenceRead(
            scan.observations.toList(),
            coverage,
            asOf,
            population.proof != null && coverage.issues.isEmpty(),
            coverageBasis = population.coverageBasis,
        )
    }

    private fun scan(population: PerfEvidencePopulation, scan: PerfEvidenceReadScan) {
        try {
            population.open()
            scan.scan()
        } catch (failure: PerfReadRefusal) {
            scan.issues += PerfIssue(failure.issue.code, EVIDENCE_SOURCE)
        } catch (failure: IOException) {
            HandledFailures.record("perf_evidence_source.scan_io", failure)
            scan.issues += PerfIssue("evidence_read_error", EVIDENCE_SOURCE)
        }
    }

    private fun unavailable(query: PerfEvidenceQuery, code: String): PerfEvidenceRead {
        costs.refused()
        return PerfEvidenceRead(
            emptyList(),
            PerfCoverage(query.fromMs, query.untilMs, 0, listOf(PerfIssue(code, EVIDENCE_SOURCE))),
            clock(),
            false,
        )
    }
}

internal val evidenceHeadPattern: Regex = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")

// Reserve 6 MiB for decoding, deduplication and the bounded retained-evidence result together.
private const val EVIDENCE_READ_RESERVE = 6L * 1_024 * 1_024

// Reserve 1 MiB while decoding coverage proof to determine a settled evidence horizon.
private const val HORIZON_BYTES = 1L * 1_024 * 1_024
