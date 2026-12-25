package splice.observability.aggregate

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfMetricRegistry
import splice.core.perf.observation.PerfMetricType
import splice.core.perf.observation.PerfObservationLimits
import splice.core.perf.observation.PerfScope

/** Fixed cell count bounds every histogram and sparse minute map, even under hostile cardinality. */
internal class PerfCells(private val memory: PerfMemoryAccount?) {
    private val entries = LinkedHashMap<PerfCellKey, PerfCell>()
    val dirtyPages = PerfDirtyPages()
    private val evictedMinutes = LinkedHashSet<Long>()
    private val capacity = PerfCellCapacity(entries, dirtyPages, memory, evictedMinutes)
    val issues = PerfMinuteIssues()

    // What was lost from minutes that get no page any more, until a durable page has reported it.
    private var losses = PerfMinuteIssues()
    var expiredBefore: Long? = null
        private set
    private var retentionFrom = Long.MIN_VALUE

    fun add(metric: String, scope: PerfScope, at: Long, value: Double): Boolean {
        val minute = minute(at)
        val target = cell(metric, scope, at) ?: run {
            markDirty(minute)
            return false
        }
        target.add(value)
        markDirty(minute)
        return true
    }

    /**
     * Carries a gauge's last reading across the minutes from [from] to [until], and marks only the minute [until]
     * is in as changed.
     *
     * A minute that has ended needs no new page for this: its last page was captured after it ended, with the same
     * reading previewed over the same span, so the page already holds what the cell now does. Until Nov 11, 2026
     * every minute was marked. A head or model that had been idle then marked, on its next request, every minute the
     * recorder held. A marked minute cannot be evicted until its page is written again, one page each five seconds,
     * so a full recorder had no minute to give up and refused the new series of the minute in progress. In the hour
     * after that day's restart it held 601 of the request log's 602 completions and lacked the tokens of
     * two requests, at 8:04:07 and 8:14:08, and its count of refused cells rose around both.
     */
    fun integrate(series: PerfSeriesKey, from: Long, until: Long, value: Double) {
        val cutoff = minute(
            until,
        ) - (PerfObservationLimits.RETAINED_MINUTES - 1) * PerfObservationLimits.AGGREGATE_MINUTE_MS
        val open = minute(until)
        var start = maxOf(from, cutoff)
        while (start < until) {
            val end = minOf(until, minute(start) + PerfObservationLimits.AGGREGATE_MINUTE_MS)
            val minute = minute(start)
            if (minute !in evictedMinutes) {
                cell(series.metric, series.scope, start)?.integrate(value, end - start)
                if (minute == open) markDirty(minute)
            }
            start = end
        }
    }

    fun expire(at: Long) {
        val cutoff = minute(
            at,
        ) - (PerfObservationLimits.RETAINED_MINUTES - 1) * PerfObservationLimits.AGGREGATE_MINUTE_MS
        // Every observation arrives here, but only a new minute can age another cell out. Both insertion
        // and marking dirty already reject minutes before retentionFrom, including late observations.
        if (cutoff <= retentionFrom) return
        retentionFrom = cutoff
        evictedMinutes.removeIf { it < cutoff }
        val expiredDirty = dirtyPages.expireBefore(cutoff)
        if (expiredDirty.isNotEmpty()) {
            expiredDirty.forEach { oldMinute ->
                val stale = entries.keys.filter { it.minute == oldMinute }
                stale.forEach(entries::remove)
                memory?.release(stale.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
                lose("checkpoint_page_expired", oldMinute)
            }
            expiredBefore = maxOf(expiredBefore ?: Long.MIN_VALUE, cutoff)
            markDirty(minute(at))
        }
        val staleClean = entries.keys.filter { it.minute < cutoff && !dirtyPages.contains(it.minute) }
        if (staleClean.isNotEmpty()) {
            staleClean.forEach(entries::remove)
            memory?.release(staleClean.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
            expiredBefore = cutoff
        }
    }

    fun markDirty(minute: Long) {
        if (minute >= retentionFrom && minute !in evictedMinutes) dirtyPages.mark(minute)
    }

    fun settlePage(minute: Long, generation: Long, durable: Boolean, empty: Boolean = false) {
        capacity.changed()
        if (empty) {
            if (dirtyPages.discardEmpty(minute, generation)) issues.mark("checkpoint_page_empty", minute)
            return
        }
        if (!durable || !dirtyPages.acknowledge(minute, generation)) return
        if (minute < retentionFrom) {
            val stale = entries.keys.filter { it.minute == minute }
            stale.forEach(entries::remove)
            memory?.release(stale.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
            if (stale.isNotEmpty()) expiredBefore = maxOf(expiredBefore ?: Long.MIN_VALUE, retentionFrom)
        }
    }

    /** Hands the losses to the page that will report them; [returnLosses] takes them back when it was not written. */
    fun takeLosses(): PerfMinuteIssues = losses.also { losses = PerfMinuteIssues() }

    fun returnLosses(taken: PerfMinuteIssues) {
        losses.addAll(taken)
    }

    private fun lose(code: String, minute: Long) {
        issues.mark(code, minute)
        losses.mark(code, minute)
    }

    fun copyMinute(minute: Long): PerfCells {
        val result = PerfCells(null)
        entries.forEach { (key, cell) -> if (key.minute == minute) result.entries[key] = cell.copy() }
        result.issues.addAll(issues)
        result.expiredBefore = expiredBefore
        result.retentionFrom = retentionFrom
        result.evictedMinutes.addAll(evictedMinutes)
        return result
    }

    fun copy(): PerfCells {
        // The process-wide snapshot permit reserves this temporary map and its returned DTO generation together.
        val result = PerfCells(null)
        entries.forEach { (key, cell) -> result.entries[key] = cell.copy() }
        result.issues.addAll(issues)
        result.expiredBefore = expiredBefore
        result.retentionFrom = retentionFrom
        result.evictedMinutes.addAll(evictedMinutes)
        return result
    }

    fun points(until: Long): List<PerfAggregatePoint> = entries.map { (key, value) -> value.point(key, until) }

    fun clear() {
        memory?.release(entries.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
        entries.clear()
        dirtyPages.clear()
        evictedMinutes.clear()
    }

    private fun cell(metric: String, scope: PerfScope, at: Long): PerfCell? {
        val key = PerfCellKey(metric, scope, minute(at))
        return entries[key] ?: createCell(key)
    }

    private fun createCell(key: PerfCellKey): PerfCell? {
        if (key.minute < retentionFrom || key.minute in evictedMinutes) {
            lose("late_observation_expired", key.minute)
            return null
        }
        if (!mayAdd(key.minute)) return null
        return PerfCell(PerfMetricRegistry.definition(key.metric)?.type == PerfMetricType.HISTOGRAM)
            .also {
                entries[key] = it
                capacity.changed()
            }
    }

    private fun mayAdd(minute: Long): Boolean {
        capacity.evictOldestBefore(minute)?.let { evicted ->
            expiredBefore = maxOf(
                expiredBefore ?: Long.MIN_VALUE,
                evicted + PerfObservationLimits.AGGREGATE_MINUTE_MS,
            )
        }
        val fits = entries.size < PerfObservationLimits.MAX_CELLS &&
            memory?.reserve(PerfObservationLimits.AGGREGATE_CELL_BYTES) != false
        if (!fits) issues.mark("aggregate_overflow", minute)
        return fits
    }

    private fun minute(at: Long): Long = Math.floorDiv(
        at,
        PerfObservationLimits.AGGREGATE_MINUTE_MS,
    ) * PerfObservationLimits.AGGREGATE_MINUTE_MS
}
