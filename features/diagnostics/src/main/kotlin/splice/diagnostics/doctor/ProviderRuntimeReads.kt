// NEW: Nov 30, 2026 (0.7.0). The runtime section reports per provider. A provider's turns run on the gateway's own
// runtime for it, whose counters /api/gateway carries, and on any head splice.toml still runs on it, whose counters
// /api/heads carries; the section said only the heads', by head name, and nothing for a provider with no head.
package splice.diagnostics.doctor

import splice.core.head.RateLimitHealth
import splice.core.topology.Topology
import splice.daemonclient.DaemonProbe
import splice.daemonclient.gateway.GatewayLineup

/** One provider's counters, keyed by the provider, and every key its turns are filed under. */
internal data class ProviderRuntimeRead(val runtime: DaemonProbe.HeadRuntime, val perfKeys: List<String>)

/** Each provider's runtime: the gateway's counters for it and those of every head splice.toml runs on it, summed. */
internal class ProviderRuntimeReads(private val lineup: GatewayLineup?, private val topology: Topology?) {

    /** The providers in the gateway's order, then any provider only a head of [heads] names. */
    fun of(heads: List<DaemonProbe.HeadRuntime>): List<ProviderRuntimeRead> {
        val served = lineup ?: GatewayLineup(emptyList())
        val gateway = served.providers.mapNotNull { provider ->
            val runtime = served.health[provider.key] ?: return@mapNotNull null
            ProviderRuntimeRead(runtime.copy(key = provider.key), listOf(provider.booksKey ?: provider.key))
        }
        val fromHeads = heads.map { ProviderRuntimeRead(it.copy(key = providerOf(it.key)), listOf(it.key)) }
        return (gateway + fromHeads).groupBy { it.runtime.key }.values.map { reads -> reads.reduce(this::merged) }
    }

    /** The provider a head serves: splice.toml says it; with no splice.toml read, the provider whose books it shares. */
    private fun providerOf(head: String): String =
        topology?.heads?.get(head)?.provider ?: lineup?.owning(head)?.key ?: head

    private fun merged(a: ProviderRuntimeRead, b: ProviderRuntimeRead): ProviderRuntimeRead {
        val rates = listOfNotNull(a.runtime.rateLimit, b.runtime.rateLimit).takeIf { it.isNotEmpty() }
            ?.let { all -> RateLimitHealth(all.sumOf { it.providerTurns }, all.sumOf { it.heldTurns }) }
        val runtime = a.runtime.copy(
            localOriginErrors = a.runtime.localOriginErrors + b.runtime.localOriginErrors,
            providerErrors = a.runtime.providerErrors + b.runtime.providerErrors,
            rateLimit = rates,
        )
        return ProviderRuntimeRead(runtime, (a.perfKeys + b.perfKeys).distinct())
    }
}
