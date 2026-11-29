// NEW: server mode (docs/specs/server-mode.md, F4). One turn's place among its provider's servers. A provider that
// lists `[[providers.<p>.upstreams]]` is several machines, and a turn stays on the one it took (its prompt cache is
// there) unless that one takes no connection: then the same request goes to another server at once. Which server, and
// when the turn has none left, is the pool's one walk (PoolWalk), which the server listener's OpenAI route takes too.
package splice.provider.openai

import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.pool.PoolWalk
import splice.core.pool.UpstreamCandidates
import splice.core.pool.UpstreamLease
import splice.core.pool.UpstreamLeaseSource
import splice.core.pool.UpstreamOffer
import splice.core.pool.UpstreamPool
import splice.core.turn.Usage
import splice.upstream.Reroute
import splice.upstream.RoundBody
import splice.upstream.VendorRoute
import splice.upstream.failure.FailedReply
import splice.upstream.transport.NoPlaceLeft
import splice.upstream.transport.TurnDeclined
import splice.upstream.transport.UpstreamEnding
import java.net.ConnectException

/** Live evidence for an authoritative Chat pool: null is uncertain, a known empty set proves absence. */
public fun interface ChatPoolModels {
    public fun candidates(model: String): UpstreamCandidates?
}

internal data class PoolTurnModel(val id: String, val observation: ChatPoolModels)

/** A turn's route into [pool]: on the server that served its [session]'s last turn while that one is healthy, else on
 *  [preferred] while a server of that name is healthy, and otherwise on the healthy server with the least in flight.
 *  The turn counts as in flight on its server from its first request until it ends. [path] is the route its requests
 *  are sent to under the server's API root. A turn server mode admitted is [served], the id its listener named it by,
 *  and takes the place server mode reserved for it in the pool. */
internal class PoolRoute(
    private val pool: UpstreamPool,
    preferred: String?,
    session: String?,
    private val path: String,
    served: String? = null,
    model: PoolTurnModel? = null,
) : VendorRoute {
    private val eligible = model?.let { ModelLeaseSource(pool, preferred, session, served, it) }
    private val walk = PoolWalk(pool, preferred, session, served, source = eligible)

    /** Each transport attempt must still target a current eligible member, without rerouting a sent request. */
    override fun noPlace(): UpstreamEnding? {
        val lease = walk.server()
        return if (eligible == null) ordinaryRefusal(lease) else eligible.refusal(lease)
    }

    private fun ordinaryRefusal(lease: UpstreamLease?): UpstreamEnding? = when {
        lease != null -> null
        pool.up -> TurnDeclined(FailureCause.Splice.Declined(pool.full()))
        else -> NoPlaceLeft(ConnectException("no upstream of ${pool.provider} is up"), places())
    }

    // Asked only after [noPlace] found the turn a place, which it keeps until it moves or ends.
    override fun target(): String {
        val server = checkNotNull(walk.server()) { "a pooled turn was sent before it had a place" }
        return server.url + path
    }

    override fun unreachable(): Reroute = if (walk.moved()) Reroute.MOVED else Reroute.NOWHERE

    override fun places(): List<String> = pool.upstreams.map { it.name }

    override fun served(): String? = walk.taken

    override fun sending(): Map<String, String> = emptyMap()

    override fun body(round: RoundBody): RoundBody? = null

    override fun written(): Unit = Unit

    override fun headersArrived(): Unit = Unit

    override fun answered(reply: FailedReply): Unit = Unit

    override fun finished(usage: Usage?): Unit = Unit

    override fun turnEnded() {
        walk.end()
    }
}

/** Only supplies slots the existing pool allocated for this model, including a server relay's reserved slot. */
private class ModelLeaseSource(
    private val pool: UpstreamPool,
    private val preferred: String?,
    private val session: String?,
    private val served: String?,
    private val model: PoolTurnModel,
) : UpstreamLeaseSource {
    private var decline: Decline? = null

    override fun take(): UpstreamLease? {
        val allowed = model.observation.candidates(model.id)
        val offered = allowed?.let { pool.offer(it, preferred, session = session, turn = served) }
        decline = when {
            offered == UpstreamOffer.Full -> pool.full()
            allowed?.isEmpty == true -> Decline.UnknownModel(model.id)
            else -> null
        }
        return (offered as? UpstreamOffer.Held)?.lease
    }

    fun refusal(lease: UpstreamLease?): UpstreamEnding? = when {
        lease == null -> decline?.let { TurnDeclined(FailureCause.Splice.Declined(it)) } ?: unavailable()
        model.observation.candidates(model.id)?.stillAllows(lease) == true -> null
        // A held place lost its eligibility, not the client's model selector.
        else -> unavailable()
    }

    // Other members can still be up for other models; do not name them all as down.
    private fun unavailable(): NoPlaceLeft =
        NoPlaceLeft(ConnectException("no eligible upstream of ${pool.provider} is available"), emptyList())
}
