package splice.core.topology.catalog

import splice.core.model.DiscoveredModel
import splice.core.model.FirstModelDefaults
import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection

internal const val FIRST_PUBLISHED_MODEL: String = "@first"

/** Resolves selectors only after the catalog has applied the head allowlist. */
public class FirstModelSelection(private val head: ServingSelection) {
    public fun refusal(provider: ProviderConfig, publishedOnly: Boolean = false): String? {
        val canList = if (publishedOnly) {
            !provider.discovery.disabledByExclude
        } else {
            provider.discovery.selectsModels(provider, head)
        }
        return "@first in pinned_model or model_slots needs model discovery on ${head.provider}"
            .takeIf { head.selectsFirstModel && !canList }
    }

    public fun resolve(
        discovery: ModelDiscoveryConfig,
        live: List<DiscoveredModel>,
        offered: List<ModelEntry>,
    ): ResolvedModels {
        val tiers = head.tierModels()
        if (!head.selectsFirstModel) return ResolvedModels(head.pinnedModel, tiers)
        val pin = head.pinnedModel == FIRST_PUBLISHED_MODEL
        val slots = tiers.filterValues { it == FIRST_PUBLISHED_MODEL }.keys.takeIf { head.modelSlots.isNotEmpty() }
            .orEmpty()
        val first = first(discovery, live, offered)
        return ResolvedModels(
            pinnedModel = if (pin) first.orEmpty() else head.pinnedModel,
            tiers = tiers.mapNotNull { (tier, id) ->
                (if (tier in slots) first else id)?.let { tier to it }
            }.toMap(),
            policy = FirstModelDefaults(pin, slots),
        )
    }

    private fun first(
        discovery: ModelDiscoveryConfig,
        live: List<DiscoveredModel>,
        offered: List<ModelEntry>,
    ): String? {
        val ids = offered.groupBy { ModelTierSuffix.strip(it.id) }
        return live.asSequence().filter { discovery.admits(it.id) }.firstNotNullOfOrNull { row ->
            if (row.id.isBlank() || row.id == FIRST_PUBLISHED_MODEL) {
                null
            } else {
                row.spellings.firstNotNullOfOrNull { ids[it]?.firstOrNull()?.id }
            }
        }
    }
}

public data class ResolvedModels(
    public val pinnedModel: String,
    public val tiers: Map<String, String>,
    public val policy: FirstModelDefaults? = null,
)
