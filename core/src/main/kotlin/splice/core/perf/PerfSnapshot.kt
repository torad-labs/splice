package splice.core.perf

/** Immutable view of a turn's recorded telemetry. */
public data class PerfSnapshot(
    val marks: Map<String, Long>,
    val counters: Map<String, Long>,
    val upstreamGapEnd: UpstreamGapEnd? = null,
)

/** Timing for a [TurnPerf] that may not be wired. */
public object TurnPerfTiming {

    /** Time a suspending [block] into [counter] when [perf] is wired; run it plain otherwise. */
    public suspend fun <T> timedOr(perf: TurnPerf?, counter: String, block: TimedWork<T>): T =
        if (perf == null) block() else perf.timed(counter, block)
}
