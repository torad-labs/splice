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

    // The declared row each published id renders: the first of its spellings that a row declares.
    private val authored: Map<String, ModelEntry> = published.mapNotNull { listed ->
        listed.spellings.firstNotNullOfOrNull(declared::get)?.let { listed.id to it }
    }.toMap()

    // A declared row decorates every published id that renders it, but its client_model presents one Claude model as one
    // row (PresentedRows), so only one of them carries it: the id equal to the declared one, else the first published.
    private val presenters: Set<String> = authored.entries
        .groupBy({ ModelTierSuffix.strip(it.value.id) }, { it.key })
        .mapNotNullTo(HashSet()) { (key, ids) -> preferred(key, ids) }

    fun entries(): List<ModelEntry> = published.map { listed ->
        authored[listed.id]?.let { row ->
            row.copy(id = listed.id, clientModel = row.clientModel.takeIf { listed.id in presenters })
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

    private fun canonical(id: String): String? = ModelTierSuffix.strip(id).let { key ->
        preferred(key, published.filter { key in it.spellings }.map { it.id })
    }

    // Which of the published [ids] that spell [key] stands for it: the one equal to it, else the first published. Pins,
    // tiers and the row presenting a client_model all choose by this one rule, so they land on the same id.
    private fun preferred(key: String, ids: List<String>): String? = ids.firstOrNull { it == key } ?: ids.firstOrNull()
}
