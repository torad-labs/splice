package splice.core.perf.observation

import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Synchronous, bounded observation creation. The observer owns persistence acknowledgement and loss accounting. */
public class PerfRecorder(
    identity: PerfIdentity,
    private val observer: PerfObserver,
    private val clock: ElapsedClock,
    private val wallClock: WallClock,
) {
    private val identity = PerfProvenance.bounded(identity)
    private val sequence = AtomicLong()
    private val recorderId = UUID.randomUUID().toString()

    public fun emit(
        scope: PerfScope,
        kind: PerfEventKind,
        values: Map<String, Double> = emptyMap(),
        links: PerfLinks = PerfLinks(),
        outcome: String? = null,
    ): Boolean = record(PerfDimensions.scope(scope), kind, values, PerfDimensions.links(links), outcome)

    /** For a request, attempt or tool: it checked its scope and links once, and every event of its stream has them. */
    internal fun record(
        scope: PerfScope,
        kind: PerfEventKind,
        values: Map<String, Double>,
        links: PerfLinks,
        outcome: String? = null,
    ): Boolean = if (observer === NoPerfObserver) {
        true
    } else {
        publish(PerfObservation(stamp(), scope, kind, values, links, outcome))
    }

    public fun request(scope: PerfScope, arrivalMonotonicMs: Long, arrivalEpochMs: Long): PerfRequestRecorder {
        val arrival = PerfStamp(nextId(), identity, arrivalEpochMs, arrivalMonotonicMs)
        val arrivalScope = PerfDimensions.scope(scope)
        val links = PerfLinks(requestId = arrival.observationId)
        val request = PerfRequestRecorder(this, arrivalScope, links, arrivalMonotonicMs)
        publish(PerfObservation(arrival, arrivalScope, PerfEventKind.REQUEST_ARRIVED, links = links))
        return request
    }

    internal fun elapsedSince(origin: Long): Long = (clock() - origin).coerceAtLeast(0)

    internal fun stamp(): PerfStamp = PerfStamp(nextId(), identity, wallClock(), clock())

    internal fun attributedStamp(origin: PerfStamp): PerfStamp = origin.copy(observationId = nextId())

    internal fun attempt(scope: PerfScope, parent: PerfLinks, transport: String): PerfAttemptRecorder {
        val start = stamp()
        val attemptScope = PerfDimensions.scope(scope.copy(transport = transport, work = "upstream", outcome = null))
        val links = PerfDimensions.links(
            parent.copy(
                attemptId = start.observationId,
                parentSpanId = parent.spanId,
                spanId = UUID.randomUUID().toString().replace("-", "").take(SPAN_HEX_LENGTH),
            ),
        )
        publish(PerfObservation(start, attemptScope, PerfEventKind.ATTEMPT_STARTED, links = links))
        return PerfAttemptRecorder(this, attemptScope, links, start.monotonicMs)
    }

    internal fun tool(scope: PerfScope, parent: PerfLinks, traceLinks: PerfLinks?): PerfToolRecorder {
        val start = stamp()
        val toolScope = PerfDimensions.scope(scope.copy(work = "tool", outcome = null))
        val native = traceLinks?.let(PerfDimensions::links)?.takeIf { it.traceId != null && it.spanId != null }
        val links = PerfDimensions.links(
            parent.copy(
                toolId = start.observationId,
                attemptId = traceLinks?.attemptId ?: parent.attemptId,
                traceId = native?.traceId ?: parent.traceId,
                traceFlags = native?.traceFlags ?: parent.traceFlags,
                parentSpanId = traceLinks?.parentSpanId ?: parent.spanId,
                spanId = native?.spanId ?: UUID.randomUUID().toString().replace("-", "").take(SPAN_HEX_LENGTH),
            ),
        )
        val values = if (native != null) mapOf("tool_native_span" to 1.0) else emptyMap()
        publish(PerfObservation(start, toolScope, PerfEventKind.TOOL_STARTED, values, links))
        return PerfToolRecorder(this, toolScope, links, start.monotonicMs, native != null)
    }

    /** An independently owned tool operation; absent inference request/attempt links remain absent. */
    public fun tool(scope: PerfScope, links: PerfLinks = PerfLinks()): PerfToolRecorder {
        val parent = PerfDimensions.links(links)
        return tool(
            scope,
            parent.copy(
                traceId = parent.traceId ?: UUID.randomUUID().toString().replace("-", ""),
                traceFlags = parent.traceFlags ?: "01",
                spanId = parent.spanId.takeIf { parent.traceId != null },
                parentSpanId = parent.parentSpanId.takeIf { parent.traceId != null },
            ),
            null,
        )
    }

    private fun nextId(): String =
        "${identity.bootId.take(PerfObservationLimits.MAX_LABEL / 2)}:$recorderId:${sequence.incrementAndGet()}"

    /** Its scope and links are already checked; its values and outcome are checked here. */
    internal fun publish(observation: PerfObservation): Boolean {
        if (observer === NoPerfObserver) return true
        val dropped = observation.values.count { (key, value) ->
            !PerfMetricRegistry.accepts(key, observation.kind, value)
        }
        val whole = dropped == 0 && observation.outcome == null
        val accepted = observer.record(if (whole) observation else admitted(observation))
        if (dropped > 0) {
            observer.record(
                PerfObservation(
                    stamp(),
                    observation.scope,
                    PerfEventKind.SELF_COST,
                    mapOf("self_dropped" to dropped.toDouble()),
                ),
            )
        }
        return accepted && dropped == 0
    }

    private fun admitted(observation: PerfObservation): PerfObservation = observation.copy(
        values = observation.values.filter { (key, value) ->
            PerfMetricRegistry.accepts(key, observation.kind, value)
        },
        outcome = observation.outcome?.let(PerfDimensions::terminalOutcome),
    )
}

// why: A span identifier is 8 bytes represented by 16 hexadecimal characters.
private const val SPAN_HEX_LENGTH = 16
