package splice.observability.aggregate

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfMetricRegistry
import splice.core.perf.observation.PerfMetricType
import splice.core.perf.observation.PerfObservationLimits
import splice.core.perf.observation.PerfScope

/**
 * Process-lifetime totals per series, beside the minute cells and independent of them.
 *
 * Exporters need cumulative counters. Until Dec 16, 2026 they rebuilt them by diffing two hours of minute cells every
 * five seconds, which needed a ledger of every (series, minute) they had read. On that day the ledger filled its 2,048
 * checkpoints within minutes of a restart and then held about 5 MB of the shared 16 MiB work budget for good. A history
 * checkpoint needs 8 MiB of it, so every minute page was refused from 18:14 on, no minute could be evicted, and the
 * accumulator refused 11.3 million of 12.7 million values. Counting totals where every value already arrives needs
 * no ledger and keeps counting when the minute cells are full.
 */
internal class PerfRunningTotals(private val memory: PerfMemoryAccount) {
    private val totals = HashMap<PerfSeriesKey, PerfCell>()
    var dropped = 0L
        private set

    fun add(metric: String, scope: PerfScope, value: Double) {
        val key = PerfSeriesKey(metric, scope)
        val cell = totals[key] ?: create(key) ?: return
        cell.add(value)
    }

    fun points(from: Long, until: Long): List<PerfAggregatePoint> =
        totals.map { (key, cell) -> cell.total(key, from, until) }

    fun clear() {
        memory.release(totals.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
        totals.clear()
    }

    private fun create(key: PerfSeriesKey): PerfCell? {
        if (totals.size >= PerfObservationLimits.MAX_TOTAL_SERIES ||
            !memory.reserve(PerfObservationLimits.AGGREGATE_CELL_BYTES)
        ) {
            dropped++
            return null
        }
        return PerfCell(PerfMetricRegistry.definition(key.metric)?.type == PerfMetricType.HISTOGRAM)
            .also { totals[key] = it }
    }
}
