// Server mode's view of the daemon's upstream pools, chat servers, pricing and external state signal.
// Split out of DaemonServer so live start/stop lifecycle stays focused and concise.
package splice.app.server

import splice.app.control.ManagedHead
import splice.core.pool.UpstreamPool
import splice.core.server.ServedTokens
import splice.core.server.UpstreamStateReading
import splice.core.topology.Dialect
import splice.core.topology.HourlyPrices
import splice.core.topology.Topology
import splice.server.ChatServer
import splice.server.HeadUpstreams

/** Live daemon state read by [DaemonHeadUpstreams] on each turn or status poll. */
internal interface ServerRuntimeView {
    fun currentTopology(): Topology

    fun currentHeads(): Map<String, ManagedHead>

    fun currentAvailability(): UpstreamStateReading?
}

internal class DaemonHeadUpstreams(
    private val pools: UpstreamPools,
    private val runtime: ServerRuntimeView,
) : HeadUpstreams {
    override fun all(): List<UpstreamPool> = pools.all()

    override fun availability(): UpstreamStateReading? = runtime.currentAvailability()

    override fun of(head: String): UpstreamPool? {
        val topology = runtime.currentTopology()
        return (topology.heads[head]?.provider ?: head.takeIf { it in topology.providers })?.let { pools.named(it) }
    }

    override fun chat(head: String): ChatServer? {
        val topology = runtime.currentTopology()
        val key = topology.heads[head]?.provider ?: return null
        val provider = topology.providers[key]?.takeIf { it.dialect == Dialect.OPENAI_CHAT } ?: return null
        return DaemonChatServer(key, provider, pools)
    }

    override fun forwarded(head: String): List<String> {
        val topology = runtime.currentTopology()
        return topology.heads[head]?.let { topology.providers[it.provider] }?.forwarded?.carried.orEmpty()
    }

    override fun price(head: String, model: String, tokens: ServedTokens): Double? =
        DaemonTurnPricing().usd(runtime.currentHeads(), head, model, tokens)

    override fun hourly(): Map<String, Double> = HourlyPrices(runtime.currentTopology().providers).prices()
}
