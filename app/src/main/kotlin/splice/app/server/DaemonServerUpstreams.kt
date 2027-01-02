package splice.app.server

import splice.app.control.ManagedHead
import splice.core.model.ModelCatalog
import splice.core.pool.UpstreamPool
import splice.core.server.ServedTokens
import splice.core.server.UpstreamStateReading
import splice.core.topology.Dialect
import splice.core.topology.HourlyPrices
import splice.core.topology.Topology
import splice.desktop.TeamNames
import splice.server.pool.PoolObservation
import splice.server.pool.UpstreamPools
import splice.server.pool.UpstreamStatePoll
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import splice.server.relay.ProviderChat

/** The server's view of the daemon's live providers and pools. Opening this view builds no runtime or poller. */
internal class DaemonServerUpstreams(
    private val topology: Topology,
    private val pools: UpstreamPools,
    private val availability: UpstreamStatePoll?,
) : HeadUpstreams {
    private data class Direct(val chat: ProviderChat, val catalog: ModelCatalog)

    private var heads: Map<String, ManagedHead> = emptyMap()
    private var direct: Map<String, Direct> = emptyMap()
    private val pricing = DaemonTurnPricing()

    /** Called before the listener starts. A legacy name keeps its meaning even if its head could not be offered. */
    fun open(heads: Map<String, ManagedHead>) {
        this.heads = heads
        val names = TeamNames(topology)
        direct = buildMap {
            for (key in topology.server.commands) {
                val provider = pools.nativeChat[key]?.takeIf { topology.resolveHeadKeys(key).isEmpty() } ?: continue
                put(key, Direct(ProviderChat(provider.endpoint, names.of(key)), provider.catalog))
            }
        }
    }

    override fun all(): List<UpstreamPool> = pools.all()

    override fun availability(): UpstreamStateReading? = availability?.reading()

    override fun of(head: String): UpstreamPool? = topology.heads[head]?.provider?.let(pools::named)

    override fun ofProvider(provider: String): UpstreamPool? = pools.named(provider)

    override fun modelSnapshot(provider: String): PoolObservation? =
        topology.providers[provider]?.takeUnless { it.discovery.disabledByExclude }
            ?.let { pools.modelSnapshot(provider)?.forServer(provider) }

    override fun providerChat(provider: String): ProviderChat? = direct[provider]?.chat

    override fun chat(head: String): ChatServer? {
        val key = topology.heads[head]?.provider ?: return null
        val provider = topology.providers[key]?.takeIf { it.dialect == Dialect.OPENAI_CHAT } ?: return null
        return DaemonChatServer(provider.baseUrl, provider.modelStamp) { pools.headers(key) }
    }

    override fun forwarded(head: String): List<String> =
        topology.heads[head]?.let { topology.providers[it.provider] }?.forwarded?.carried.orEmpty()

    override fun price(head: String, model: String, tokens: ServedTokens): Double? =
        pricing.usd(heads[head]?.statusline?.catalog, model, tokens)

    override fun providerPrice(provider: String, model: String, tokens: ServedTokens): Double? =
        pricing.usd(direct[provider]?.catalog, model, tokens)

    override fun hourly(): Map<String, Double> = HourlyPrices(topology.providers).prices()
}
