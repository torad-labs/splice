package splice.core.topology.catalog

import splice.core.model.DiscoveredModel
import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection

/** A checked publication owns the IDs and order. Declarations can constrain and decorate it, not add to it. */
internal class PoolCatalogRows(
    private val provider: ProviderConfig,
    private val head: ServingSelection,
    live: List<DiscoveredModel>,
) {
    private val allowed = head.models?.mapTo(HashSet()) { ModelTierSuffix.strip(it.id) }
    private val published = live.filter { provider.discovery.admits(it.id) && allowed(it) }
    private val declared = provider.models.associateBy { ModelTierSuffix.strip(it.id) }

    fun entries(): List<ModelEntry> = published.map { listed ->
        val authored = listed.spellings.firstNotNullOfOrNull(declared::get)
        authored?.copy(id = listed.id) ?: provider.pinnedOnly(listed.id).let { seed ->
            seed.copy(
                label = listed.label,
                contextWindow = listed.contextWindow?.takeIf { it > 0 } ?: seed.contextWindow,
                discovered = true,
            )
        }
    }

    fun resolve(selection: ResolvedModels): ResolvedModels {
        val pin = if (head is ServingSelection.Gateway && head.pinnedModel.isBlank()) {
            published.firstOrNull()?.id
        } else {
            canonical(selection.pinnedModel)
        }
        val slots = selection.tiers.mapNotNull { (tier, id) -> canonical(id)?.let { tier to it } }.toMap()
        return selection.copy(pinnedModel = pin.orEmpty(), tiers = slots)
    }

    private fun allowed(listed: DiscoveredModel): Boolean =
        allowed?.let { ids -> listed.spellings.any { it in ids } } ?: true

    private fun canonical(id: String): String? =
        published.firstOrNull { ModelTierSuffix.strip(id) in it.spellings }?.id
}
