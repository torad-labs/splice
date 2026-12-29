package splice.models.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.model.ModelTierSuffix

/** How the gateway selects which models from a provider to advertise in `/door/v1/models`. */
@Serializable
public enum class ModelServeMode(public val wire: String) {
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
public data class ProviderModelPolicy(
    val mode: ModelServeMode = ModelServeMode.LATEST,
    @SerialName("enabled_ids") val enabledIds: List<String> = emptyList(),
    @SerialName("disabled_ids") val disabledIds: List<String> = emptyList(),
) {
    /** Effective serving mode, folding legacy `custom` into `none` (when it names no model) or `latest` (preserving
     *  overrides). */
    public val effectiveMode: ModelServeMode
        get() = when (mode) {
            ModelServeMode.CUSTOM -> if (named(enabledIds).isEmpty()) ModelServeMode.NONE else ModelServeMode.LATEST
            ModelServeMode.ALL -> ModelServeMode.ALL
            ModelServeMode.LATEST -> ModelServeMode.LATEST
            ModelServeMode.NONE -> ModelServeMode.NONE
        }

    /** The models [ids] name, each once under its bare id; a blank entry names none. */
    internal fun named(ids: List<String>): List<String> = ids
        .map { ModelTierSuffix.strip(it).trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
}

/** Whole gateway model serving policy across all providers. Absent or empty = LATEST for every provider. */
@Serializable
public data class GatewayModelPolicy(
    val version: Int = GATEWAY_MODELS_VERSION,
    val providers: Map<String, ProviderModelPolicy> = emptyMap(),
) {
    /** Effective policy for [providerKey]; unconfigured providers default to [ModelServeMode.LATEST]. */
    public fun forProvider(providerKey: String): ProviderModelPolicy =
        providers[providerKey] ?: ProviderModelPolicy(ModelServeMode.LATEST)

    /** Returns a copy with [providerKey] set to [policy]; setting bare [ModelServeMode.LATEST] restores the default.
     *  Legacy [ModelServeMode.CUSTOM] writes normalize to [ModelServeMode.NONE] (empty) or [ModelServeMode.LATEST]
     *  with overrides so future API-discovered models are never frozen out. */
    public fun withProvider(providerKey: String, policy: ProviderModelPolicy): GatewayModelPolicy {
        val next = LinkedHashMap(providers)
        val mode = policy.effectiveMode
        val disabled = policy.named(policy.disabledIds)
        val enabled = policy.named(policy.enabledIds).filterNot { it in disabled }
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
}

// Version 1 is the existing gateway-models.json wire format. Optional exclusions need no migration.
private const val GATEWAY_MODELS_VERSION = 1
