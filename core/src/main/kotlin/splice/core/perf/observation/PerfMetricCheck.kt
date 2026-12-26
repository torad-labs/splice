package splice.core.perf.observation

/** What a metric's definition says about its readings, worked out once: a stream asks for every event it carries. */
internal class PerfMetricCheck(definition: PerfMetricDefinition) {
    private val events = definition.events
    private val flag = definition.id in FLAG_METRICS
    private val whole = definition.id in WHOLE_NUMBER_METRICS
    private val histogram = definition.type == PerfMetricType.HISTOGRAM

    val usage: Boolean = PerfEventKind.USAGE_RECORDED in events
    val attemptMilestone: Boolean = histogram && PerfEventKind.PROTOCOL_PROGRESS in events
    val boundaryTiming: Boolean = histogram && PerfEventKind.REQUEST_FINISHED in events &&
        (PerfEventKind.CONTENT_PROGRESS in events || PerfEventKind.CLIENT_PROGRESS in events)

    fun accepts(kind: PerfEventKind, value: Double): Boolean = kind in events && valid(value)

    private fun valid(value: Double): Boolean = if (flag) {
        value == 0.0 || value == 1.0
    } else {
        value.isFinite() && value in 0.0..MAX_MEASUREMENT && (!whole || value % 1.0 == 0.0)
    }
}

// why: Bound accepted sample magnitudes before summation; larger inputs count as dropped observations.
private const val MAX_MEASUREMENT = 1.0e18
private val FLAG_METRICS = setOf("gate_saturated", "tool_native_span")
private val WHOLE_NUMBER_METRICS = setOf(
    "tool_calls_per_turn",
    "tool_timeouts",
    "tool_cancelled",
    "tool_admission_depth",
    "tool_admission_capacity",
    "tool_occupied_cells",
    "tool_buffered_bytes",
)
