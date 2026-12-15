package splice.core.topology.gateway

import splice.core.topology.HeadModels
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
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

    /** Why two declared rows act as one on this pooled provider, or null: it serves the ids its servers publish, and rows
     *  differing only by a tier suffix decorate the same ids ([DeclaredPoolRows]), so only the last of them applies. */
    internal fun foldedRows(): String? = FOLDED_ROWS.takeIf { published && DeclaredPoolRows(provider).folds }

    /** Only authored rows are available before discovery. An empty gateway roster is legal. */
    internal fun rosterRefusal(): String? = if (published) {
        provider.catalogRefusal(selection, publishedOnly = true)
    } else {
        (HeadModels(provider).select(selection, provider.models) as? HeadModels.Roster.Refused)?.detail
    }
}

private const val FOLDED_ROWS =
    "two rows name one model once a tier suffix is set aside; a pool serves the ids its servers publish, so only the " +
        "last of them decorates it"
