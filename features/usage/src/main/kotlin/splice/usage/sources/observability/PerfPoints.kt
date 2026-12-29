package splice.usage.sources.observability

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfScope
import java.io.IOException

/** One point per series, added up over time the same way for a read and for an hour file. */
internal class PerfPoints {
    private val series = LinkedHashMap<Pair<String, PerfScope>, PerfAggregatePoint>()

    operator fun contains(point: PerfAggregatePoint): Boolean = (point.metric to point.scope) in series

    fun add(point: PerfAggregatePoint) {
        val key = point.metric to point.scope
        val previous = series[key]
        series[key] = if (previous == null) point else merged(previous, point)
    }

    /** The points held; removing one through it lets the point go. */
    fun iterator(): MutableIterator<PerfAggregatePoint> = series.values.iterator()

    fun toList(): List<PerfAggregatePoint> = series.values.toList()

    /** Refuses histograms of different shapes: their counts belong to different bounds, so no sum of them is true. */
    private fun merged(a: PerfAggregatePoint, b: PerfAggregatePoint): PerfAggregatePoint {
        if (a.buckets.size != b.buckets.size) throw IOException("aggregate histogram schema changed")
        return a.copy(
            fromMs = minOf(a.fromMs, b.fromMs),
            untilMs = maxOf(a.untilMs, b.untilMs),
            count = a.count + b.count,
            sum = a.sum + b.sum,
            min = listOfNotNull(a.min, b.min).minOrNull(),
            max = listOfNotNull(a.max, b.max).maxOrNull(),
            buckets = a.buckets.indices.map { a.buckets[it] + b.buckets[it] },
            last = if (b.untilMs >= a.untilMs) b.last else a.last,
            weightedSum = a.weightedSum + b.weightedSum,
            coveredMs = a.coveredMs + b.coveredMs,
        )
    }
}
