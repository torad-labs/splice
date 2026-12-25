package splice.desktop.catalog

import splice.desktop.DoorProvider
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ModelSelection

/** The picker candidates and the one visibility decision a provider's discovery and preview share. */
public class ProviderPicker(
    public val provider: DoorProvider,
    public val models: List<ServedModel>,
    policy: GatewayModelPolicy,
) {
    public val selection: ModelSelection = ModelSelection(
        policy = policy.forProvider(provider.key),
        candidateIds = models.map { it.fact.id },
        slotIds = provider.tiers.values,
        configuredPin = provider.configuredPinnedModel,
        declaredIds = models.filter { model -> model.rows.any { !it.discovered } }.map { it.fact.id },
        usesLogin = provider.usesLogin,
        created = models.mapNotNull { model -> model.fact.created?.let { model.fact.id to it } }.toMap(),
    )
}

/** Policy never changes the routing lineup. Apply it within one surface, before client ID deduplication. */
public class PickerListing(
    providers: List<DoorProvider>,
    public val discovered: List<ServedModel>,
    policy: GatewayModelPolicy,
) {
    public val byProvider: Map<String, ProviderPicker>
    public val served: List<ServedModel>

    init {
        val grouped = discovered.groupBy { it.provider.key }
        byProvider = providers.associate { it.key to ProviderPicker(it, grouped[it.key].orEmpty(), policy) }
        served = discovered.filter { it.canonicalId in byProvider.getValue(it.provider.key).selection.servedIds }
    }
}
