package splice.app.desktop.catalog

import splice.app.provider.ServedProvider
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ModelSelection

/** The picker candidates and the one visibility decision a provider's discovery and preview share. */
internal class ProviderPicker(
    val provider: ServedProvider,
    val models: List<ServedModel>,
    policy: GatewayModelPolicy,
) {
    val selection = ModelSelection(
        policy = policy.forProvider(provider.key),
        candidateIds = models.map { it.fact.id },
        slotIds = provider.tiers.values,
        configuredPin = provider.configuredPinnedModel,
        declaredIds = models.filter { model -> model.rows.any { !it.discovered } }.map { it.fact.id },
        usesLogin = provider.usesLogin,
    )
}

/** Policy never changes the routing lineup. Apply it within one surface, before client ID deduplication. */
internal class PickerListing(
    providers: List<ServedProvider>,
    val discovered: List<ServedModel>,
    policy: GatewayModelPolicy,
) {
    val byProvider: Map<String, ProviderPicker>
    val served: List<ServedModel>

    init {
        val grouped = discovered.groupBy { it.provider.key }
        byProvider = providers.associate { it.key to ProviderPicker(it, grouped[it.key].orEmpty(), policy) }
        served = discovered.filter { it.canonicalId in byProvider.getValue(it.provider.key).selection.servedIds }
    }
}
