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

    // A declared row decorates every published id that spells it, but its client_model presents one Claude model as one
    // row (PresentedRows), so only one of them carries it: the id equal to the declared one, else the first published.
    private val presenters: Map<String, String> = declared.keys.mapNotNull { key ->
        val spelled = published.filter { key in it.spellings }
        (spelled.firstOrNull { it.id == key } ?: spelled.firstOrNull())?.let { key to it.id }
    }.toMap()

    fun entries(): List<ModelEntry> = published.map { listed ->
        val authored = listed.spellings.firstNotNullOfOrNull(declared::get)
        authored?.let { row ->
            val presents = presenters[ModelTierSuffix.strip(row.id)] == listed.id
            row.copy(id = listed.id, clientModel = row.clientModel.takeIf { presents })
        } ?: provider.pinnedOnly(listed.id).let { seed ->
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
