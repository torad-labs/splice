package splice.server.pool

import splice.core.pool.UpstreamLease
import splice.core.pool.UpstreamLeaseSource
import splice.core.pool.UpstreamOffer
import splice.core.pool.UpstreamPool

/** The live model evidence for the pool, in the same view the readiness route reads. */
internal fun interface PoolObservationReader {
    fun read(): PoolObservation?
}

/** Holds an actual eligible slot at admission, before counting the person's turn. Failover reads current evidence
 *  for the same model; it cannot fall back to ordinary pool selection. */
internal class PoolModelTurn(
    private val pool: UpstreamPool,
    private val model: String,
    private val preferred: String?,
    private val observe: PoolObservationReader,
) : UpstreamLeaseSource {
    private var held: UpstreamLease? = null
    private var ended = false

    @Synchronized
    fun reserve(cap: Int): UpstreamOffer {
        val allowed = observe.read()?.eligible(model) ?: return UpstreamOffer.Unavailable
        val offered = pool.offer(allowed, preferred, cap)
        if (offered is UpstreamOffer.Held) held = offered.lease
        return offered
    }

    @Synchronized
    override fun take(): UpstreamLease? {
        if (ended) return null
        val reserved = held
        held = null
        val allowed = observe.read()?.eligible(model)
        if (reserved != null && allowed?.stillAllows(reserved) == true) return reserved
        reserved?.release()
        return allowed?.let { (pool.offer(it, preferred) as? UpstreamOffer.Held)?.lease }
    }

    /** Gives back a reservation never transferred to the relay. The relay releases any lease it claimed. */
    @Synchronized
    fun release() {
        ended = true
        held?.release()
        held = null
    }
}
