package splice.core.perf.observation

/** A request's single terminal owner. Refining the scope moves live gauges without moving its arrival population. */
public class PerfRequestRecorder internal constructor(
    private val recorder: PerfRecorder,
    initialScope: PerfScope,
    initialLinks: PerfLinks,
    private val arrivalMonotonicMs: Long,
) {
    private val lock = Any()
    private var currentScope = initialScope
    private var currentLinks = initialLinks
    private var finished = false
    private var admitted = false
    private val measurements = PerfRequestMeasurements()
    private val canonicalUsage = PerfCanonicalUsage(recorder)

    public val links: PerfLinks get() = synchronized(lock) { currentLinks }
    public val scope: PerfScope get() = synchronized(lock) { currentScope }

    public fun attempt(transport: String): PerfAttemptRecorder = synchronized(lock) {
        recorder.attempt(currentScope, currentLinks, transport)
    }

    public fun tool(traceLinks: PerfLinks? = null): PerfToolRecorder = synchronized(lock) {
        recorder.tool(currentScope, currentLinks, traceLinks)
    }

    public fun usage(values: Map<String, Double>): Boolean = synchronized(lock) { canonicalUsage.record(values) }

    /** Refines the scope, and the links when [links] names new ones; without, the ones it has now stand. */
    public fun update(scope: PerfScope, links: PerfLinks? = null): Unit = synchronized(lock) {
        if (!finished) {
            currentScope = PerfDimensions.scope(scope)
            if (links != null) {
                currentLinks = PerfDimensions.links(links).copy(requestId = currentLinks.requestId)
            }
            recorder.record(currentScope, PerfEventKind.CHECKPOINT, emptyMap(), currentLinks)
        }
    }

    public fun observe(
        kind: PerfEventKind,
        values: Map<String, Double> = emptyMap(),
        outcome: String? = null,
    ): Boolean = synchronized(lock) {
        when {
            kind == PerfEventKind.USAGE_RECORDED -> usage(values)
            finished || kind == PerfEventKind.REQUEST_ARRIVED -> false
            kind == PerfEventKind.REQUEST_FINISHED -> finish(outcome ?: "?", values)
            kind == PerfEventKind.REQUEST_ADMITTED && admitted -> false
            else -> observeOpen(kind, values, outcome)
        }
    }

    /** Retain the request-level maximum without emitting another event or histogram sample. */
    public fun recordUpstreamGap(ms: Long): Unit = synchronized(lock) {
        if (!finished) measurements.observe(PerfEventKind.GAP, mapOf("upstream_gap_ms" to ms.toDouble()))
    }

    public fun finish(outcome: String, values: Map<String, Double> = emptyMap()): Boolean = synchronized(lock) {
        if (finished) return false
        finished = true
        val terminal = PerfObservation(
            recorder.stamp(),
            currentScope,
            PerfEventKind.REQUEST_FINISHED,
            measurements.terminal(values, elapsedMs()),
            currentLinks,
            PerfDimensions.terminalOutcome(outcome),
        )
        val recorded = recorder.publish(terminal)
        val usageRecorded = canonicalUsage.finish(terminal, values)
        recorded && usageRecorded
    }

    public fun elapsedMs(): Long = recorder.elapsedSince(arrivalMonotonicMs)

    private fun observeOpen(kind: PerfEventKind, values: Map<String, Double>, outcome: String?): Boolean {
        if (kind == PerfEventKind.REQUEST_ADMITTED) admitted = true
        val news = measurements.news(values)
        if (news.isEmpty() && values.isNotEmpty()) return false
        measurements.observe(kind, news)
        val recorded = recorder.record(currentScope, kind, news, currentLinks, outcome)
        return recorded && news.size == values.size
    }
}
