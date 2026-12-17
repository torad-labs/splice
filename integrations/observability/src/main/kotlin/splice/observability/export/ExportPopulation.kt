package splice.observability.export

import splice.core.perf.observation.PerfAggregatePoint

/** Counter/histogram population arithmetic. */
internal object ExportPopulation {
    fun merge(previous: PerfAggregatePoint, delta: PerfAggregatePoint): PerfAggregatePoint = previous.copy(
        fromMs = minOf(previous.fromMs, delta.fromMs),
        untilMs = maxOf(previous.untilMs, delta.untilMs),
        count = previous.count + delta.count,
        sum = previous.sum + delta.sum,
        min = listOfNotNull(previous.min, delta.min).minOrNull(),
        max = listOfNotNull(previous.max, delta.max).maxOrNull(),
        buckets = delta.buckets.mapIndexed { i, n -> n + (previous.buckets.getOrNull(i) ?: 0L) },
    )
}
