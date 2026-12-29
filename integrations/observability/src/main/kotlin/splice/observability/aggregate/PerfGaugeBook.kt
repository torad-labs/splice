package splice.observability.aggregate

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfObservationLimits
import splice.core.perf.observation.PerfScope

/** Event transitions integrate exactly; unchanged samples do not become counter deltas. */
internal class PerfGaugeBook(private val cells: PerfCells, private val memory: PerfMemoryAccount) {
    private data class Reading(val value: Double, val at: Long)
    private var readings = LinkedHashMap<PerfSeriesKey, Reading>()
    var dropped = 0L
        private set

    fun set(metric: String, scope: PerfScope, value: Double, at: Long): Boolean {
        val key = PerfSeriesKey(metric, scope)
        val previous = readings[key]
        if (previous == null && !reserve()) {
            dropped++
            return false
        }
        if (previous != null) cells.integrate(key, previous.at, at, previous.value)
        readings[key] = Reading(value, at)
        return cells.add(metric, scope, at, value)
    }

    fun change(metric: String, scope: PerfScope, delta: Double, at: Long) {
        val previous = readings[PerfSeriesKey(metric, scope)]?.value ?: 0.0
        set(metric, scope, (previous + delta).coerceAtLeast(0.0), at)
    }

    /** Ends every reading where the clock's [gap] begins and takes it up again where the gap ends. */
    fun skip(gap: PerfClockSpan) {
        preview(cells, gap.fromMs)
        readings.replaceAll { _, reading -> reading.copy(at = gap.untilMs) }
    }

    fun preview(target: PerfCells, until: Long) {
        readings.forEach { (key, reading) -> target.integrate(key, reading.at, until, reading.value) }
    }

    fun previewMinute(target: PerfCells, minute: Long, until: Long) {
        val end = minOf(until, minute + PerfObservationLimits.AGGREGATE_MINUTE_MS)
        readings.forEach { (key, reading) ->
            val from = maxOf(minute, reading.at)
            if (end > from) target.integrate(key, from, end, reading.value)
        }
    }

    /** Each gauge's latest reading, timed from when it was read until [until]. */
    fun latest(until: Long): List<PerfAggregatePoint> = readings.map { (key, reading) ->
        PerfAggregatePoint(
            key.metric, key.scope, reading.at, maxOf(reading.at, until), 1, reading.value,
            reading.value, reading.value, last = reading.value,
        )
    }

    fun hasReadings(): Boolean = readings.isNotEmpty()

    /** Asked only while [hasReadings]. */
    fun oldestReadingAt(): Long = readings.values.minOf(Reading::at)

    fun clear() {
        memory.release(readings.size * PerfObservationLimits.GAUGE_BYTES)
        readings = LinkedHashMap()
    }

    private fun reserve(): Boolean = readings.size < PerfObservationLimits.MAX_GAUGES &&
        memory.reserve(PerfObservationLimits.GAUGE_BYTES)
}
