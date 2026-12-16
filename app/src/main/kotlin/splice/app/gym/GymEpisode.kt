package splice.app.gym

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.GymOutcome
import splice.core.turn.GymRequestObservation
import splice.core.turn.GymTransport
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfaceTurnMetrics

// Give settled rows time to arrive without making a management close wait for inference indefinitely.
private const val GYM_DRAIN_MS = 5_000L

/** One ordering lock for admission, producer totals, sequence allocation, release and revocation.
 * Only the subscriber suspends on delivery. Neither projection nor a stream write holds this monitor. */
internal class GymEpisode(
    val stream: GymStream,
    private val launcher: GymLauncher,
    capacity: Int,
    val reason: String?,
) : ToolSurfaceEventSink {
    private val delivery = GymDelivery(this, capacity)
    private val settled = CompletableDeferred<Unit>()
    private val seen = mutableSetOf<String>()
    private var revoked = false
    private var closing = false
    private var sealed = false
    private var interrupted = false
    private var lost = false
    private var seq = 0
    private var requests = 0
    private var upstreams = 0
    private var turns = 0
    private var denied = 0
    private var mcpDenied = 0
    private val awaitingShape = mutableSetOf<Turn>()

    @Synchronized
    fun accepting(): Boolean = live() && !closing && reason == null

    @Synchronized
    fun begin(request: GymRequest): GymRequestObservation? {
        if (!accepting() || request.id in seen) return null
        // Starts waiting for counts still consume the episode's admission budget.
        if (seq + awaitingShape.size >= MAX_DATA) {
            lost = true
            return null
        }
        seen.add(request.id)
        requests++
        val turn = Turn(request)
        // A policied turn publishes its start with shaping counts before its first other fact.
        if (stream.toolPolicyDigest == null) offer(request, GymFact.Start(null)) else awaitingShape.add(turn)
        return turn
    }

    private inner class Turn(private val request: GymRequest) : GymRequestObservation {
        private var ordinal = 0
        private var ended = false
        private var calls = 0
        private var metrics: ToolSurfaceTurnMetrics? = null
        private val active: Boolean get() = !ended && !sealed && live()

        fun start(applied: ToolSurfaceTurnMetrics? = null) {
            val digest = stream.toolPolicyDigest ?: return
            if (!awaitingShape.remove(this)) return
            metrics = applied ?: ToolSurfaceTurnMetrics(digest, 0, 0)
            offer(request, GymFact.Start(metrics))
        }

        override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
            synchronized(this@GymEpisode) {
                if (!active || stream.toolPolicyDigest == null) return
                val valid = metrics.filteredToolsCount in 0..metrics.declaredToolsCount
                if (!valid || metrics.policyDigest != stream.toolPolicyDigest) lost = true else start(metrics)
            }
        }

        override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
            synchronized(this@GymEpisode) {
                if (!active || stream.toolPolicyDigest == null) return
                start()
                denied++
                offer(request, GymFact.Denied(mode, ++calls))
            }
        }

        override fun upstream(transport: GymTransport, status: Int?, elapsedMs: Long) {
            synchronized(this@GymEpisode) {
                if (!active) return
                start()
                upstreams++
                if (++ordinal > MAX_UPSTREAM) {
                    lost = true
                } else {
                    offer(request, GymFact.Send(ordinal, transport, status, elapsedMs))
                }
            }
        }

        override fun completed(outcome: GymOutcome, usage: ObservedUsage?) {
            synchronized(this@GymEpisode) {
                if (!active) return
                start()
                ended = true
                turns++
                offer(request, GymFact.End(outcome, usage, metrics, calls))
                if (closing && turns == requests) settled.complete(Unit)
            }
        }
    }

    // MCP runs between model turns. Never invent a request or borrow a concurrent turn's identity.
    @Synchronized
    override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
        if (!accepting() || stream.toolPolicyDigest == null) return
        denied++
        offer(null, GymFact.Denied(mode, ++mcpDenied))
    }

    private fun offer(request: GymRequest?, fact: GymFact) {
        if (seq >= MAX_DATA) {
            lost = true
            return
        }
        val ticket = GymTicket(++seq, request, fact)
        if (!delivery.offer(ticket)) lost = true
    }

    suspend fun close(): Boolean {
        synchronized(this) {
            if (!live() || closing) return false
            closing = true
            if (requests == turns) settled.complete(Unit)
        }
        val closed: Boolean
        try {
            withTimeoutOrNull(GYM_DRAIN_MS) { settled.await() }
        } finally {
            synchronized(this) {
                closed = live()
                if (closed) {
                    awaitingShape.toList().forEach { it.start() }
                    interrupted = requests != turns
                    sealed = true
                    seq++ // the terminal has its own slot, even if the data queue is full
                    delivery.signal()
                }
            }
        }
        return closed
    }

    @Synchronized
    fun revoke(): Deferred<Unit>? {
        revoked = true
        seen.clear()
        awaitingShape.clear()
        settled.complete(Unit)
        return delivery.revoke()
    }

    private fun live(): Boolean {
        if (!revoked && !launcher.live()) revoke()
        return !revoked
    }

    @Synchronized
    fun subscribe(): Deferred<Unit>? = if (live()) delivery.subscribe() else null

    fun responseEnded() = delivery.responseEnded()

    private fun terminal(): GymTicket {
        val coverage = when {
            reason != null -> "unsupported"
            lost -> "lost"
            interrupted -> "interrupted"
            else -> "complete"
        }
        val calls = stream.toolPolicyDigest?.let { denied }
        return GymTicket(seq, null, GymFact.Seal(coverage, requests, upstreams, turns, calls))
    }

    @Synchronized
    fun release(): GymTicket? {
        if (!live()) return null
        return delivery.take() ?: if (sealed) terminal() else null
    }

    @Synchronized
    fun projectionFailed() {
        lost = true
    }

    suspend fun pump(write: GymWrite) = delivery.pump(write)
}
