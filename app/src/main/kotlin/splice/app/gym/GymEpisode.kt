package splice.app.gym

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.turn.GymOutcome
import splice.core.turn.GymRequestObservation
import splice.core.turn.GymTransport
import splice.core.turn.ObservedUsage

// Give settled rows time to arrive without making a management close wait for inference indefinitely.
private const val GYM_DRAIN_MS = 5_000L

/** One ordering lock for admission, producer totals, sequence allocation, release and revocation.
 * Only the subscriber suspends on delivery. Neither projection nor a stream write holds this monitor. */
internal class GymEpisode(
    val stream: GymStream,
    private val launcher: GymLauncher,
    capacity: Int,
    val reason: String?,
) {
    private val delivery = GymDelivery(this, capacity)
    private val settled = CompletableDeferred<Unit>()
    private val seen = mutableSetOf<String>()
    private var subscribed = false
    private var revoked = false
    private var closing = false
    private var sealed = false
    private var interrupted = false
    private var lost = false
    private var seq = 0
    private var requests = 0
    private var upstreams = 0
    private var turns = 0

    @Synchronized
    fun accepting(): Boolean = live() && !closing && reason == null

    @Synchronized
    fun begin(request: GymRequest): GymRequestObservation? {
        if (!accepting() || request.id in seen) return null
        if (seq >= MAX_DATA) {
            lost = true
            return null
        }
        seen.add(request.id)
        requests++
        offer(request, GymFact.Start)
        return Turn(request)
    }

    private inner class Turn(private val request: GymRequest) : GymRequestObservation {
        private var ordinal = 0
        private var ended = false
        private val active: Boolean get() = !ended && !sealed && live()

        override fun upstream(transport: GymTransport, status: Int?, elapsedMs: Long) {
            synchronized(this@GymEpisode) {
                if (!active) return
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
                ended = true
                turns++
                offer(request, GymFact.End(outcome, usage))
                if (closing && turns == requests) settled.complete(Unit)
            }
        }
    }

    private fun offer(request: GymRequest, fact: GymFact) {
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
        settled.complete(Unit)
        return delivery.revoke()
    }

    private fun live(): Boolean {
        if (!revoked && !launcher.live()) revoke()
        return !revoked
    }

    @Synchronized
    fun subscribe(): Boolean {
        if (subscribed || !live()) return false
        subscribed = true
        return true
    }

    private fun terminal(): GymTicket {
        val coverage = when {
            reason != null -> "unsupported"
            lost -> "lost"
            interrupted -> "interrupted"
            else -> "complete"
        }
        return GymTicket(seq, null, GymFact.Seal(coverage, requests, upstreams, turns))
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
