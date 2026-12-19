package splice.observability.aggregate

import splice.core.perf.observation.PerfDimensions
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfObservationLimits
import splice.core.perf.observation.PerfScope

/** Separate request/attempt/tool handles; identifiers never become a metric key or dimension. */
internal class PerfLifecycle(
    private val cells: PerfCells,
    private val totals: PerfRunningTotals,
    private val gauges: PerfGaugeBook,
    private val scopes: PerfScopeBudget,
    private val memory: PerfMemoryAccount,
) {
    private var active = HashMap<String, PerfScope>()
    private val terminals = PerfRecentIds(memory)
    var dropped = 0L
        private set
    var orphanTerminals = 0L
        private set

    /** The handle's bytes become observation and lifecycle tombstones, under the accumulator's monitor. */
    fun terminalReservation(event: PerfObservation): Long {
        val key = terminalKey(event) ?: return 0L
        if (key !in active || terminals.contains(key)) return 0L
        return PerfObservationLimits.HANDLE_BYTES - PerfObservationLimits.ID_BYTES
    }

    private fun terminalKey(event: PerfObservation): String? = when (event.kind) {
        PerfEventKind.REQUEST_FINISHED -> event.links.requestId?.let { "$REQUESTS:$it" }
        PerfEventKind.ATTEMPT_FINISHED -> event.links.attemptId?.let { "$ATTEMPT_FAMILY:$it" }
        PerfEventKind.TOOL_FINISHED -> event.links.toolId?.let { "tools:$it" }
        PerfEventKind.REQUEST_ARRIVED, PerfEventKind.ATTEMPT_STARTED, PerfEventKind.TOOL_STARTED,
        PerfEventKind.REQUEST_ADMITTED, PerfEventKind.PROTOCOL_PROGRESS, PerfEventKind.CONTENT_PROGRESS,
        PerfEventKind.CLIENT_PROGRESS, PerfEventKind.GAP, PerfEventKind.GATE_STATE, PerfEventKind.TOOL_PHASE,
        PerfEventKind.RUNTIME, PerfEventKind.SELF_COST, PerfEventKind.CHECKPOINT, PerfEventKind.USAGE_RECORDED,
        -> null
    }

    fun record(event: PerfObservation, at: Long, terminalReservation: Long): Boolean = when (event.kind) {
        PerfEventKind.REQUEST_ARRIVED -> start(REQUESTS, event.links.requestId, event.scope, at)
        PerfEventKind.ATTEMPT_STARTED -> start(ATTEMPT_FAMILY, event.links.attemptId, event.scope, at)
        PerfEventKind.TOOL_STARTED -> start("tools", event.links.toolId, event.scope, at)
        PerfEventKind.REQUEST_FINISHED -> finish(REQUESTS, event.links.requestId, event, at, terminalReservation)
        PerfEventKind.ATTEMPT_FINISHED -> finish(ATTEMPT_FAMILY, event.links.attemptId, event, at, terminalReservation)
        PerfEventKind.TOOL_FINISHED -> finish("tools", event.links.toolId, event, at, terminalReservation)
        PerfEventKind.REQUEST_ADMITTED, PerfEventKind.PROTOCOL_PROGRESS, PerfEventKind.CONTENT_PROGRESS,
        PerfEventKind.CLIENT_PROGRESS, PerfEventKind.GAP, PerfEventKind.GATE_STATE, PerfEventKind.TOOL_PHASE,
        PerfEventKind.RUNTIME, PerfEventKind.SELF_COST, PerfEventKind.CHECKPOINT, PerfEventKind.USAGE_RECORDED,
        -> transition(event, at)
    }

    private fun transition(event: PerfObservation, at: Long): Boolean {
        if (event.kind == PerfEventKind.CHECKPOINT || event.kind == PerfEventKind.REQUEST_ADMITTED) {
            refine(REQUESTS, event.links.requestId, event.scope, at)
            refine(ATTEMPT_FAMILY, event.links.attemptId, event.scope, at)
            refine("tools", event.links.toolId, event.scope, at)
        }
        if (event.kind == PerfEventKind.REQUEST_ADMITTED) count("requests_admitted", event.scope, at)
        return true
    }

    private fun start(family: String, id: String?, scope: PerfScope, at: Long): Boolean {
        val key = id?.let { "$family:$it" }
        if (key?.let(::alreadyKnown) == true) return false
        val live = scopes.bound(liveMetric(family), scope.copy(outcome = null))
        count(if (family == REQUESTS) "requests_arrived" else "${family}_started", live, at)
        if (key == null || !reserveHandle()) {
            dropped++
        } else {
            active[key] = live
            gauges.change(liveMetric(family), live, 1.0, at)
        }
        return true
    }

    private fun liveMetric(family: String): String = "${family}_live"

    private fun alreadyKnown(key: String): Boolean = key in active || terminals.contains(key)

    private fun reserveHandle(): Boolean = active.size < PerfObservationLimits.MAX_HANDLES &&
        memory.reserve(PerfObservationLimits.HANDLE_BYTES)

    fun clear() {
        memory.release(active.size * PerfObservationLimits.HANDLE_BYTES)
        active = HashMap()
        terminals.clear()
    }

    private fun finish(family: String, id: String?, event: PerfObservation, at: Long, reserved: Long): Boolean {
        val key = id?.let { "$family:$it" }
        val previous = key?.let(active::get)
        val terminalBytes = if (previous != null) PerfObservationLimits.HANDLE_BYTES - reserved else 0L
        if (key != null && !terminals.add(key, terminalBytes)) return false
        if (previous != null) active.remove(key)
        if (previous != null) gauges.change(liveMetric(family), previous, -1.0, at) else orphanTerminals++
        val scope = event.scope.copy(outcome = event.outcome?.let(PerfDimensions::outcome) ?: "unknown")
        count("${family}_finished", scope, at)
        if (family == REQUESTS) count(requestOutcome(scope.outcome), scope, at)
        return true
    }

    private fun refine(family: String, id: String?, scope: PerfScope, at: Long) {
        val key = id?.let { "$family:$it" } ?: return
        val old = active[key] ?: return
        val replacement = scopes.bound(liveMetric(family), scope.copy(outcome = null))
        if (old != replacement) {
            gauges.change(liveMetric(family), old, -1.0, at)
            gauges.change(liveMetric(family), replacement, 1.0, at)
            active[key] = replacement
        }
    }

    private fun count(metric: String, scope: PerfScope, at: Long) {
        val bounded = scopes.bound(metric, scope)
        totals.add(metric, bounded, 1.0)
        cells.add(metric, bounded, at, 1.0)
    }

    /** The scope a value is counted under: a terminal event's values carry its outcome, others none. */
    fun valueScope(event: PerfObservation): PerfScope = when (event.kind) {
        PerfEventKind.REQUEST_FINISHED, PerfEventKind.ATTEMPT_FINISHED, PerfEventKind.TOOL_FINISHED,
        PerfEventKind.USAGE_RECORDED,
        ->
            event.scope.copy(outcome = event.outcome?.let(PerfDimensions::outcome) ?: "unknown")
        PerfEventKind.REQUEST_ARRIVED, PerfEventKind.REQUEST_ADMITTED, PerfEventKind.ATTEMPT_STARTED,
        PerfEventKind.PROTOCOL_PROGRESS, PerfEventKind.CONTENT_PROGRESS, PerfEventKind.CLIENT_PROGRESS,
        PerfEventKind.GAP, PerfEventKind.GATE_STATE, PerfEventKind.TOOL_STARTED, PerfEventKind.TOOL_PHASE,
        PerfEventKind.RUNTIME, PerfEventKind.SELF_COST, PerfEventKind.CHECKPOINT,
        -> event.scope.copy(outcome = null)
    }

    private fun requestOutcome(outcome: String?): String = when (outcome) {
        "good" -> "requests_good"
        "unknown", null -> "requests_unknown"
        else -> "requests_bad"
    }
}

private const val REQUESTS = "requests"

private const val ATTEMPT_FAMILY = "attempts"
