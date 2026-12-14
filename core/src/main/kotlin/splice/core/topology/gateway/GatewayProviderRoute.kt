package splice.core.topology.gateway

import splice.core.model.PresentedRows
import splice.core.topology.HeadModels
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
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

    /** Why this provider can never have a catalog, whatever discovery finds: its first model, or a row the catalog would
     *  not present ([PresentedRows.refusal]), which would stop the daemon building the provider at start. */
    internal fun staticRefusal(): String? =
        FirstModelSelection(selection).refusal(provider, published) ?: PresentedRows.refusal(provider.models)

    /** Only authored rows are available before discovery. An empty gateway roster is legal. */
    internal fun rosterRefusal(): String? = if (published) {
        provider.catalogRefusal(selection, publishedOnly = true)
    } else {
        (HeadModels(provider).select(selection, provider.models) as? HeadModels.Roster.Refused)?.detail
    }
}
