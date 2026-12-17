package splice.core.perf.observation

import kotlinx.serialization.Serializable

/** Minute points are cumulative replacements keyed by boot/config/metric/scope/fromMs, never additive snapshots. */
@Serializable
public data class PerfAggregateSnapshot(
    val identity: PerfIdentity,
    val fromMs: Long,
    val untilMs: Long,
    val points: List<PerfAggregatePoint>,
    val coverage: PerfCoverage,
)

public fun interface PerfAggregateSource {
    public fun snapshot(): PerfAggregateSnapshot
}

/** Process-lifetime cumulative points: counters and histograms since start, gauges at their latest reading. */
public fun interface PerfTotalsSource {
    public fun totals(): PerfAggregateSnapshot
}
