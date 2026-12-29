package splice.usage.sources.observability

import splice.core.perf.observation.PerfAggregatePoint
import java.io.IOException

/** One series over two stretches of time, added together the same way for a read and for an hour file. */
internal object PerfPoints {
    /** Refuses histograms of different shapes: their counts belong to different bounds, so no sum of them is true. */
    fun merge(a: PerfAggregatePoint, b: PerfAggregatePoint): PerfAggregatePoint {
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
