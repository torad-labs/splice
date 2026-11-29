// Per-provider gateway model serving policy, stored owner-only in `<state>/gateway-models.json`.
// Default for unconfigured providers is LATEST (newest version per model family), keeping `/door/v1/models` pickers
// clean while leaving DesktopLineup routing unfiltered so already-open sessions or scripts on older models keep
// running cleanly. Users can switch any provider (or all providers) to ALL or CUSTOM live with no restart.
package splice.app.desktop.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.app.desktop.record.StateRecords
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

    @SerialName("custom")
    CUSTOM("custom"),
}

/** Serving policy for one provider: `latest` (default), `all`, or `custom` with explicit [enabledIds]. */
@Serializable
internal data class ProviderModelPolicy(
    val mode: ModelServeMode = ModelServeMode.LATEST,
    @SerialName("enabled_ids") val enabledIds: List<String> = emptyList(),
)

/** Whole gateway model serving policy across all providers. Absent or empty = LATEST for every provider. */
@Serializable
internal data class GatewayModelPolicy(
    val version: Int = GATEWAY_MODELS_VERSION,
    val providers: Map<String, ProviderModelPolicy> = emptyMap(),
) {
    /** Effective policy for [providerKey]; unconfigured providers default to [ModelServeMode.LATEST]. */
    fun forProvider(providerKey: String): ProviderModelPolicy =
        providers[providerKey] ?: ProviderModelPolicy(ModelServeMode.LATEST)

    /** The canonical model IDs served for [providerKey] out of [candidateIds]. */
    fun servedIds(
        providerKey: String,
        candidateIds: List<String>,
        selector: LatestModelSelector = LatestModelSelector(),
    ): Set<String> {
        val canonical = candidateIds.map { ModelTierSuffix.strip(it) }.filter { it.isNotEmpty() }
        val rule = forProvider(providerKey)
        return when (rule.mode) {
            ModelServeMode.ALL -> canonical.toSet()
            ModelServeMode.LATEST -> selector.select(canonical)
            ModelServeMode.CUSTOM -> {
                val allowed = rule.enabledIds.map { ModelTierSuffix.strip(it) }.toSet()
                canonical.filter { it in allowed }.toSet()
            }
        }
    }

    /** Filters [models] according to each provider's effective policy (defaulting unconfigured providers to LATEST). */
    fun filterServed(models: List<ServedModel>): List<ServedModel> {
        if (models.isEmpty()) return models
        val selector = LatestModelSelector()
        val allowedByProvider = models.groupBy { it.provider.key }.mapValues { (provider, group) ->
            servedIds(provider, group.map { it.fact.id }, selector)
        }
        return models.filter { model ->
            val allowed = allowedByProvider[model.provider.key]
            allowed == null || ModelTierSuffix.strip(model.fact.id) in allowed
        }
    }

    /** Returns a copy with [providerKey] set to [policy]; setting [ModelServeMode.LATEST] restores the default. */
    fun withProvider(providerKey: String, policy: ProviderModelPolicy): GatewayModelPolicy {
        val next = LinkedHashMap(providers)
        if (policy.mode == ModelServeMode.LATEST) {
            next.remove(providerKey)
        } else {
            val cleaned = if (policy.mode == ModelServeMode.CUSTOM) {
                policy.enabledIds
                    .map { ModelTierSuffix.strip(it).trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted()
            } else {
                emptyList()
            }
            next[providerKey] = ProviderModelPolicy(policy.mode, cleaned)
        }
        return copy(version = GATEWAY_MODELS_VERSION, providers = next)
    }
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
