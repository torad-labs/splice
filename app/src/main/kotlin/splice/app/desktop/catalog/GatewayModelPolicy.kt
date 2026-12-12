// Per-provider gateway model serving policy, stored owner-only in `<state>/gateway-models.json`.
// Default for unconfigured providers is LATEST (newest version per model family), keeping `/door/v1/models` pickers
// clean while leaving DesktopLineup routing unfiltered so already-open sessions or scripts on older models keep
// running cleanly. Users can switch any provider (or all providers) to ALL or CUSTOM live with no restart.
package splice.app.desktop.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.app.desktop.record.StateRecords
import splice.app.provider.ServedProvider
import splice.core.model.ModelTierSuffix
import splice.core.util.LogSink
import java.nio.file.Path

/** How the gateway selects which models from a provider to advertise in `/door/v1/models`. */
@Serializable
internal enum class ModelServeMode(val wire: String) {
    @SerialName("all")
    ALL("all"),

    @SerialName("latest")
    LATEST("latest"),

    @SerialName("none")
    NONE("none"),

    /** Legacy persisted mode; normalized on read/write so new API-discovered models are never frozen out. */
    @SerialName("custom")
    CUSTOM("custom"),
}

/** Serving policy for one provider: `latest` (default), `all`, or `none`, plus optional per-model overrides.
 *  New models discovered from a provider's API join `latest` (when newest in their family) and `all` automatically
 *  unless explicitly listed in [disabledIds]. */
@Serializable
internal data class ProviderModelPolicy(
    val mode: ModelServeMode = ModelServeMode.LATEST,
    @SerialName("enabled_ids") val enabledIds: List<String> = emptyList(),
    @SerialName("disabled_ids") val disabledIds: List<String> = emptyList(),
) {
    /** Effective serving mode, folding legacy `custom` into `none` (when empty) or `latest` (preserving overrides). */
    val effectiveMode: ModelServeMode
        get() = when (mode) {
            ModelServeMode.CUSTOM -> if (enabledIds.isEmpty()) ModelServeMode.NONE else ModelServeMode.LATEST
            ModelServeMode.ALL -> ModelServeMode.ALL
            ModelServeMode.LATEST -> ModelServeMode.LATEST
            ModelServeMode.NONE -> ModelServeMode.NONE
        }
}

/** Whole gateway model serving policy across all providers. Absent or empty = LATEST for every provider. */
@Serializable
internal data class GatewayModelPolicy(
    val version: Int = GATEWAY_MODELS_VERSION,
    val providers: Map<String, ProviderModelPolicy> = emptyMap(),
) {
    /** Effective policy for [providerKey]; unconfigured providers default to [ModelServeMode.LATEST]. */
    fun forProvider(providerKey: String): ProviderModelPolicy =
        providers[providerKey] ?: ProviderModelPolicy(ModelServeMode.LATEST)

    /** Canonical model IDs that default `latest` mode must always keep for [provider]: explicitly assigned tier
     *  slots (`model_slots`), an explicitly configured `pinned_model`, and explicitly declared static models on
     *  non-login (API-key / custom / local) providers. Only IDs present in [models] are returned. */
    fun preservedIds(provider: ServedProvider, models: List<ServedModel>): Set<String> {
        val available = models.map { ModelTierSuffix.strip(it.fact.id) }.filter { it.isNotEmpty() }.toSet()
        if (available.isEmpty()) return emptySet()
        val configured = buildSet {
            provider.tiers.values.forEach { add(ModelTierSuffix.strip(it)) }
            provider.configuredPinnedModel?.let { add(ModelTierSuffix.strip(it)) }
            if (!provider.usesLogin) {
                models.filter { model -> model.rows.any { !it.discovered } }
                    .forEach { add(ModelTierSuffix.strip(it.fact.id)) }
            }
        }
        return configured.filterTo(LinkedHashSet()) { it in available }
    }

    /** The canonical model IDs chosen by `latest` mode for [provider], combining [LatestModelSelector] with
     *  [preservedIds] so configured slots, explicit pins, and manually declared static models are never hidden. */
    fun latestIds(
        provider: ServedProvider,
        models: List<ServedModel>,
        selector: LatestModelSelector = LatestModelSelector(),
    ): Set<String> {
        val canonical = models.map { ModelTierSuffix.strip(it.fact.id) }.filter { it.isNotEmpty() }
        return selector.select(canonical) + preservedIds(provider, models)
    }

    /** The canonical model IDs served for [provider] out of [models]. */
    fun servedIds(
        provider: ServedProvider,
        models: List<ServedModel>,
        selector: LatestModelSelector = LatestModelSelector(),
    ): Set<String> = servedIds(
        providerKey = provider.key,
        candidateIds = models.map { it.fact.id },
        selector = selector,
        preservedIds = preservedIds(provider, models),
    )

    /** The canonical model IDs served for [providerKey] out of [candidateIds], preserving [preservedIds] in `latest`
     *  mode so explicitly slotted, pinned, or manually declared static models are never hidden from `/v1/models`.
     *  Models discovered later from a provider's API are never blocked by an allowlist — only [ProviderModelPolicy.disabledIds]
     *  or [ModelServeMode.NONE] hides them. */
    fun servedIds(
        providerKey: String,
        candidateIds: List<String>,
        selector: LatestModelSelector = LatestModelSelector(),
        preservedIds: Set<String> = emptySet(),
    ): Set<String> {
        val canonical = candidateIds.map { ModelTierSuffix.strip(it) }.filter { it.isNotEmpty() }
        val canonicalSet = canonical.toSet()
        val rule = forProvider(providerKey)
        val excluded = rule.disabledIds.map { ModelTierSuffix.strip(it) }.toSet()
        val included = rule.enabledIds.map { ModelTierSuffix.strip(it) }.filter { it in canonicalSet }
        val base = when (rule.effectiveMode) {
            ModelServeMode.ALL -> canonicalSet
            ModelServeMode.NONE -> emptySet()
            ModelServeMode.LATEST, ModelServeMode.CUSTOM -> {
                val preserved = preservedIds.map { ModelTierSuffix.strip(it) }.filter { it in canonicalSet }
                selector.select(canonical) + preserved + included
            }
        }
        return (base - excluded).filterTo(LinkedHashSet()) { it in canonicalSet }
    }

    /** Filters [models] according to each provider's effective policy (defaulting unconfigured providers to LATEST). */
    fun filterServed(models: List<ServedModel>): List<ServedModel> {
        if (models.isEmpty()) return models
        val selector = LatestModelSelector()
        val allowedByProvider = models.groupBy { it.provider.key }.mapValues { (_, group) ->
            servedIds(group.first().provider, group, selector)
        }
        return models.filter { model ->
            val allowed = allowedByProvider[model.provider.key]
            allowed == null || ModelTierSuffix.strip(model.fact.id) in allowed
        }
    }

    /** Returns a copy with [providerKey] set to [policy]; setting bare [ModelServeMode.LATEST] restores the default.
     *  Legacy [ModelServeMode.CUSTOM] writes normalize to [ModelServeMode.NONE] (empty) or [ModelServeMode.LATEST]
     *  with overrides so future API-discovered models are never frozen out. */
    fun withProvider(providerKey: String, policy: ProviderModelPolicy): GatewayModelPolicy {
        val next = LinkedHashMap(providers)
        val mode = policy.effectiveMode
        val disabled = cleanIds(policy.disabledIds)
        val enabled = cleanIds(policy.enabledIds).filterNot { it in disabled }
        val stored = when (mode) {
            ModelServeMode.NONE -> ProviderModelPolicy(ModelServeMode.NONE)
            ModelServeMode.ALL -> ProviderModelPolicy(ModelServeMode.ALL, disabledIds = disabled)
            ModelServeMode.LATEST, ModelServeMode.CUSTOM ->
                ProviderModelPolicy(ModelServeMode.LATEST, enabledIds = enabled, disabledIds = disabled)
        }
        if (stored == ProviderModelPolicy(ModelServeMode.LATEST)) {
            next.remove(providerKey)
        } else {
            next[providerKey] = stored
        }
        return copy(version = GATEWAY_MODELS_VERSION, providers = next)
    }

    private fun cleanIds(ids: List<String>): List<String> = ids
        .map { ModelTierSuffix.strip(it).trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
}

/** Live source of the current [GatewayModelPolicy], read per request without caching. */
internal fun interface GatewayModelPolicySource {
    operator fun invoke(): GatewayModelPolicy
}

/** Atomic owner-only persistence for `<state>/gateway-models.json`. */
internal class GatewayModelPolicyStore(
    stateDir: Path,
    log: LogSink,
) : StateRecords<GatewayModelPolicy>(
    stateDir.resolve(GATEWAY_MODELS_FILE),
    GatewayModelPolicy.serializer(),
    GatewayModelPolicy(),
    "gateway-models",
    log,
)

// Schema version written into `<state>/gateway-models.json` for forward-compatible persistence.
internal const val GATEWAY_MODELS_VERSION = 1
internal const val GATEWAY_MODELS_FILE = "gateway-models.json"
