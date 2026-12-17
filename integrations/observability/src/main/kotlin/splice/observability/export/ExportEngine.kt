package splice.observability.export

import kotlinx.serialization.json.JsonObject
import splice.core.perf.export.PerfExportConfig
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfTotalsSource
import splice.core.util.Cancellables
import splice.core.util.PerfWorkBudget
import splice.core.util.PerfWorkPhase
import splice.core.util.WallClock
import java.util.concurrent.atomic.AtomicBoolean

internal class ExportEngine(
    private val config: PerfExportConfig,
    private val identity: PerfIdentity,
    private val source: PerfTotalsSource,
    private val queue: ExportQueue,
    private val clock: WallClock,
    private val closed: AtomicBoolean = AtomicBoolean(),
) : AutoCloseable {
    private val transport = if (config.enabled) OtlpTransport(config) else null
    private val metricSamplingEnabled = config.prometheus || transport?.metrics != null
    private val traces = ExportTraces()
    private val scrapes = PrometheusScrapes(config.prometheus, clock)
    private val coverage = ExportCoverage()
    val metricsStatus = ExportSignalStatus()
    val tracesStatus = ExportSignalStatus()
    val logsStatus = ExportSignalStatus()
    private val queueDrainer = ExportQueueDrainer(queue, transport, traces, tracesStatus, logsStatus, clock)

    fun prometheus(): String = scrapes.text()
    fun scrape(): PerfScrape = scrapes.scrape()
    fun scrapeStatus(): JsonObject = scrapes.status()
    fun coverage(): JsonObject = coverage.json(clock(), traces.dropped, traces.missingContext)

    fun tick(timeoutMs: Long, finalTick: Boolean = false): Boolean =
        PerfWorkPhase.awaitExportWork(timeoutMs)?.use {
            if (closed.get() && !finalTick) {
                false
            } else {
                val drained = drainBatch()
                val sampled = !metricSamplingEnabled || sampleEnabled()
                sampled && drained
            }
        } ?: false

    fun drain(): Boolean = exportWork { drainBatch() }

    private fun drainBatch(): Boolean = queueDrainer.drain()

    /**
     * Waits for a checkpoint to finish instead of skipping. A skipped sample costs nothing, so the next one lands in
     * the same spot of the five-second checkpoint cycle and is skipped again: on Dec 17, 2026 the live scrape went
     * stale for good 25 minutes after start. A sample that runs takes time, which moves the next one past the window.
     */
    fun sample(): Boolean {
        val phase = PerfWorkPhase.awaitExportWork(SAMPLE_PHASE_WAIT_MS)
        if (phase == null) {
            metricsStatus.dropped.incrementAndGet()
            return false
        }
        return phase.use { if (closed.get()) false else !metricSamplingEnabled || sampleEnabled() }
    }

    private fun exportWork(work: ExportPhaseWork): Boolean =
        PerfWorkPhase.tryExportWork()?.use { if (closed.get()) false else work.run() } ?: true

    private fun sampleEnabled(): Boolean {
        val lease = PerfWorkBudget.acquire(CONVERSION_BYTES) ?: return sampleBusy()
        return lease.use {
            val snapshot = totals()
            if (snapshot.identity != identity) {
                metricsStatus.failed.incrementAndGet()
                if (config.prometheus) scrapes.fail("source_failed")
                return@use false
            }
            val points = ExportPoints.of(snapshot.points)
            val dropped = snapshot.coverage.issues.filter { it.code == SERIES_OVERFLOW }.sumOf { it.count }
            val scrapeOk = !config.prometheus || scrapes.publish(points, dropped, snapshot.untilMs)
            val coverageOk = coverage.update(snapshot.coverage, snapshot.untilMs, dropped, clock())
            if (!coverageOk) metricsStatus.dropped.incrementAndGet()
            exportMetrics(points) && scrapeOk && coverageOk
        }
    }

    private fun totals(): PerfAggregateSnapshot {
        var completed = false
        return Cancellables.withCleanup(
            cleanup = { if (!completed && config.prometheus) scrapes.fail("source_failed") },
        ) {
            source.totals().also { completed = true }
        }
    }

    private fun exportMetrics(points: List<PerfAggregatePoint>): Boolean {
        val exporter = transport?.metrics ?: return true
        val data = OtlpMetricData.of(points)
        if (data.isEmpty()) return true
        metricsStatus.enqueued.addAndGet(data.size.toLong())
        metricsStatus.pending.addAndGet(data.size.toLong())
        return metricsStatus.finish(exporter.export(data), data.size, clock())
    }

    private fun sampleBusy(): Boolean {
        metricsStatus.dropped.incrementAndGet()
        if (config.prometheus) scrapes.fail("busy")
        return false
    }

    override fun close() {
        closed.set(true)
        transport?.shutdown()?.join(EXPORT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        queue.close()
        logsStatus.dropped.addAndGet(logsStatus.pending.getAndSet(0))
        traces.close()
        coverage.close()
        scrapes.close()
    }
}

private fun interface ExportPhaseWork {
    fun run(): Boolean
}

// Wait at most four seconds for a checkpoint to release the phase, under the five-second sampling interval, so a
// long checkpoint costs one sample and never queues the next behind it.
private const val SAMPLE_PHASE_WAIT_MS = 4_000L

// Reserve 2 MiB for snapshot-to-SDK conversion; contention skips the sample instead of borrowing unbounded memory.
private const val CONVERSION_BYTES = 2L * 1_024 * 1_024

// The source's count of values left out because its series cap was full; exported as splice_export_dropped_total.
private const val SERIES_OVERFLOW = "series_overflow"
