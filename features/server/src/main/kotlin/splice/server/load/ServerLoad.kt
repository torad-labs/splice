// NEW: server mode (#791, load and drain). What the whole server may hold at once, beside what each person may
// (PersonLimits): a small fixed pool of model servers takes so many turns and no more, whoever sends them. Two caps,
// each 0 for none: `[server.limits] inflight_total`, the server's turns in flight together; and
// `inflight_per_upstream`, the turns each server of a provider that is several may hold, which refuses a turn on such
// a provider once its healthy servers have no place left, every lease and every place reserved for a turn admitted
// before it counted (UpstreamPool.reserve). A turn past either is refused at once, never queued, with
// `busy_status` (429 or 503), `Retry-After: busy_retry_after` and `busy_message` or splice's own sentence, and it
// counts toward neither. Its place is given back with its person's, through the one slot the turn holds (TurnSlot):
// as the last part of the turn's answer is handed to its connection (AnswersInFlight), or when its client hangs up.
//
// It is also where a stop's drain is said (`[server] drain_seconds`): from the moment the listener starts to stop,
// every new turn is refused with a 503 and `Retry-After` and `/health` answers that the server is draining. What the
// stop then waits for is the listener's answers on the wire (AnswersInFlight), which outlast the turns counted here.
package splice.server.load

import splice.core.pool.UpstreamOffer
import splice.core.pool.UpstreamPool
import splice.core.topology.ServerLimits
import splice.core.wire.HttpStatus
import splice.server.pool.PoolModelTurn
import splice.server.profile.LimitVerdict
import splice.server.relay.ServedCommand
import splice.server.relay.UpstreamApi
import java.nio.file.Path

private enum class ServingPhase { Serving, Draining, Retiring }

internal class ServerLoad(
    private val limits: ServerLimits,
    private val upstreams: UpstreamApi,
    slotsDir: Path? = null,
) {
    /** The listener's answers on the wire: what a stop's drain waits for, and what gives a turn's place back as the
     *  last part of its answer goes out. */
    val answers = AnswersInFlight()

    private val slots: SharedInflightSlots? = slotsDir?.let(::SharedInflightSlots)

    // Every occupied server-wide place in this worker, including turns still reading the model they need.
    @Volatile
    private var held = 0

    @Volatile
    private var phase = ServingPhase.Serving

    /** From the first moment of drain or handover, every new turn is refused. */
    val draining: Boolean get() = phase != ServingPhase.Serving

    /** A successor is taking the socket: do not begin auth checks against this worker's departing state. */
    val retiring: Boolean get() = phase == ServingPhase.Retiring

    /** The seconds a transient server refusal asks clients to wait (`[server.limits] busy_retry_after`). */
    val retryAfterSeconds: Long get() = limits.busyRetryAfter.toLong()

    /** Holds a server-wide place before a route may have to read a body to choose an upstream. */
    fun begin(): LimitVerdict<Place> {
        drainRefusal()?.let { return it }
        val shared = slots ?: return register(null)
        return when (val result = shared.tryAcquire(limits.inflightTotal)) {
            is SharedSlotAcquire.Full -> overTotal(result.held)
            is SharedSlotAcquire.Admitted -> register(result.lease).also {
                if (it is LimitVerdict.Refused) shared.release(result.lease)
            }
            SharedSlotAcquire.Unavailable -> LimitVerdict.Refused(
                "this server cannot check its turn capacity; try again later",
                limits.busyRetryAfter.toLong(),
                HttpStatus.SERVICE_UNAVAILABLE,
            )
        }
    }

    @Synchronized
    private fun register(lease: Path?): LimitVerdict<Place> {
        drainRefusal()?.let { return it }
        val capped = limits.inflightTotal > 0 && held >= limits.inflightTotal
        if (lease == null && capped) return overTotal(held)
        held++
        return LimitVerdict.Admitted(Place(lease))
    }

    /** A place in the server, with an upstream reservation only once the route knows where it can go. */
    inner class Place(private val lease: Path?) {
        private var pool: UpstreamPool? = null
        private var reservedTurn: String? = null
        private var model: PoolModelTurn? = null
        private var returned = false

        fun reserve(command: ServedCommand, requested: PoolModelTurn?, turn: String): LimitVerdict.Refused? =
            synchronized(this@ServerLoad) {
                val target = if (requested == null && limits.inflightPerUpstream > 0) upstreams.pool(command) else null
                // The body read may have suspended while a drain began. Do not commit a placement after that.
                val refused = drainRefusal() ?: overUpstream(target, turn, requested)
                if (refused == null) {
                    pool = target
                    reservedTurn = turn.takeIf { target != null }
                    model = requested
                }
                refused
            }

        fun giveBack() {
            synchronized(this@ServerLoad) {
                if (returned) return
                returned = true
                held -= 1
                reservedTurn?.let { pool?.unreserve(it) }
                model?.release()
            }
            if (lease != null) slots?.release(lease)
        }
    }

    private fun overUpstream(pool: UpstreamPool?, turn: String, model: PoolModelTurn?): LimitVerdict.Refused? {
        if (model == null) return pool?.let { overPool(it, turn) }
        return when (model.reserve(limits.inflightPerUpstream)) {
            is UpstreamOffer.Held -> null
            UpstreamOffer.Unavailable -> LimitVerdict.Refused(
                "there is no ready upstream for this model",
                limits.busyRetryAfter.toLong(),
                HttpStatus.SERVICE_UNAVAILABLE,
            )
            UpstreamOffer.Full -> busy("every upstream eligible for this model is at its turn cap; try again later")
        }
    }

    /** Why the next turn is past the server-wide cap. */
    private fun overTotal(active: Int): LimitVerdict.Refused {
        val total = limits.inflightTotal
        return busy(
            "this server already has $active turns in flight, the most it takes at once " +
                "(inflight_total = $total); the next can start when one of them ends",
        )
    }

    /** Why the turn named [turn] is past `inflight_per_upstream` on [pool]: its healthy servers have no place left once
     *  every lease and every place reserved for a turn admitted before it are counted. An admitted turn reserves its
     *  place in the pool here, atomically, and its first lease takes it (UpstreamPool.reserve). */
    private fun overPool(pool: UpstreamPool, turn: String): LimitVerdict.Refused? {
        val each = limits.inflightPerUpstream
        if (pool.reserve(turn, each)) return null
        val healthy = pool.readings().filter { it.healthy }
        return busy(
            "every upstream of ${pool.provider} (${healthy.joinToString(", ") { it.name }}) already has $each turns " +
                "in flight, the most each takes at once (inflight_per_upstream = $each); the next can start when one " +
                "of them ends",
        )
    }

    /** Why a new turn is refused while the server drains, and how long its client waits; null while it serves. */
    fun drainRefusal(): LimitVerdict.Refused? = LimitVerdict.Refused(
        "this server is stopping: it takes no new request while the turns in flight finish; try again in " +
            "${limits.busyRetryAfter} s",
        limits.busyRetryAfter.toLong(),
        HttpStatus.SERVICE_UNAVAILABLE,
    ).takeIf { draining }

    /** Refuses every new turn from now: the stop's drain has begun. */
    @Synchronized
    fun refuseNew() {
        if (phase == ServingPhase.Serving) phase = ServingPhase.Draining
    }

    @Synchronized
    fun retire() {
        phase = ServingPhase.Retiring
    }

    fun retryReleasedPlaces() {
        slots?.retryReleases()
    }

    /** How many turns the server has in flight now. */
    fun inflight(): Int = held

    /** A turn refused for a cap of the server's, as `[server.limits]` says such a refusal is answered. */
    private fun busy(why: String): LimitVerdict.Refused =
        LimitVerdict.Refused(
            limits.busyMessage.ifBlank { why },
            limits.busyRetryAfter.toLong(),
            limits.busyStatus ?: HttpStatus.TOO_MANY_REQUESTS,
        )
}
