package splice.usage.perf.query

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfScope

/** The first minute of head `h` as a live recorder holds it: 2 arrivals for `selected` and 5 for `other`. */
internal object TwoModelMinute {
    val live: PerfAggregateSnapshot = PerfAggregateSnapshot(
        PerfIdentity("boot", "build", "1", "rev"),
        0,
        60_000,
        listOf(point("selected", 2), point("other", 5)),
        PerfCoverage(0, 60_000, 60_000),
    )

    private fun point(model: String, count: Long): PerfAggregatePoint = PerfAggregatePoint(
        "requests_arrived",
        PerfScope(head = "h", model = model),
        0,
        60_000,
        count,
        count.toDouble(),
        1.0,
        1.0,
    )
}
