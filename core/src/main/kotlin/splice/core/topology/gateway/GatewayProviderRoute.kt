package splice.core.topology.gateway

import splice.core.topology.HeadModels
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.topology.TopologyFinding
import splice.core.topology.catalog.DeclaredPoolRows
import splice.core.topology.catalog.FirstModelSelection

/** The same selection is used to validate a provider before discovery and to serve it afterward. */
public class GatewayProviderRoute(
    key: String,
    public val provider: ProviderConfig,
    publishedOnly: Boolean = false,
) {
    private val published = publishedOnly && !provider.discovery.disabledByExclude

    public val selection: ServingSelection.Gateway = ServingSelection.Gateway(
        provider = key,
        config = provider,
        discoveryPrefix = GatewaySelectorPrefixes.canonical(key),
        pinnedModel = provider.pinnedModel ?: provider.models.firstOrNull()?.id.takeUnless { published }.orEmpty(),
    )

    internal fun staticRefusal(): String? = FirstModelSelection(selection).refusal(provider, published)

    /** A warning at each declared row this pooled provider never applies: it serves the ids its servers publish, and a
     *  later row naming the same model, tier suffix set aside, decorates them instead ([DeclaredPoolRows]). */
    internal fun replacedRows(): List<TopologyFinding> = if (published) {
        DeclaredPoolRows(provider).replaced.map { row ->
            TopologyFinding("providers.${selection.provider}.models[${row.id}]", REPLACED_ROW)
        }
    } else {
        emptyList()
    }

    /** Only authored rows are available before discovery. An empty gateway roster is legal. */
    internal fun rosterRefusal(): String? = if (published) {
        provider.catalogRefusal(selection, publishedOnly = true)
    } else {
        (HeadModels(provider).select(selection, provider.models) as? HeadModels.Roster.Refused)?.detail
    }
}

private const val REPLACED_ROW =
    "a later row names the same model once a tier suffix is set aside; a pool serves the ids its servers publish, so " +
        "only that row decorates them"
