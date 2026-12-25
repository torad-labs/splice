package splice.models.catalog

import splice.core.model.ModelTierSuffix

/**
 * Picker visibility for one provider's current candidates. IDs here are upstream IDs, never routing
 * selectors. Only explicit pins, slots and non-login declarations survive family collapse in latest;
 * none of these can add an absent model or override an explicit exclusion. [created] is when the provider says a
 * candidate came out, in Unix seconds ([CatalogModel.created]), for each one it dates.
 */
public class ModelSelection(
    public val policy: ProviderModelPolicy,
    candidateIds: List<String>,
    slotIds: Collection<String> = emptyList(),
    configuredPin: String? = null,
    declaredIds: Collection<String> = emptyList(),
    usesLogin: Boolean = false,
    created: Map<String, Long> = emptyMap(),
) {
    private val available = candidateIds.mapNotNullTo(linkedSetOf()) {
        ModelTierSuffix.strip(it).takeIf(String::isNotEmpty)
    }

    /** Also used for the control preview when a different mode is active. */
    public val latestIds: Set<String> by lazy {
        val preserved = buildSet {
            slotIds.forEach { add(ModelTierSuffix.strip(it)) }
            configuredPin?.let { add(ModelTierSuffix.strip(it)) }
            if (!usesLogin) declaredIds.forEach { add(ModelTierSuffix.strip(it)) }
        }
        val latest = LatestModelSelector().select(available.toList(), created)
        available.filterTo(linkedSetOf()) { it in latest || it in preserved }
    }

    /** In catalog order, regardless of order in the saved policy. */
    public val servedIds: Set<String> = when (policy.effectiveMode) {
        ModelServeMode.NONE -> emptySet()
        ModelServeMode.ALL -> available
        ModelServeMode.LATEST, ModelServeMode.CUSTOM -> {
            val included = policy.enabledIds.mapTo(hashSetOf(), ModelTierSuffix::strip)
            available.filterTo(linkedSetOf()) { it in latestIds || it in included }
        }
    } - policy.disabledIds.map(ModelTierSuffix::strip).toSet()
}
