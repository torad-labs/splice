// Request body parsing and validation for `PATCH /api/gateway/models` and `PATCH /api/gateway/defaults`.
package splice.app.control.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.desktop.DesktopService
import splice.models.catalog.ModelServeMode
import splice.models.catalog.ProviderModelPolicy

internal class GatewayPatchParser {
    suspend fun parseModels(body: JsonObject, opened: DesktopService): ModelPatchResult {
        val preset = JsonScalars.str(body, "preset")
        val providersObj = body["providers"]
        return when {
            preset != null -> parsePreset(preset, body, opened)
            providersObj != null -> parseMultiProvider(providersObj)
            else -> parseSingleProvider(body)
        }
    }

    fun parseDefaults(body: JsonObject): DefaultsParse {
        val acc = DefaultsBuilder()
        var error: String? = null
        for ((key, value) in body) {
            error = acc.applyField(key, value)
            if (error != null) break
        }
        return error?.let(DefaultsParse::Invalid) ?: acc.build()
    }

    private fun parseSingleProvider(body: JsonObject): ModelPatchResult {
        val provider = JsonScalars.str(body, "provider")?.trim()?.takeIf { it.isNotEmpty() }
        val policy = parseProviderPolicy(body)
        return when {
            provider == null -> ModelPatchResult.Invalid("specify `provider`, `providers`, or `preset`")
            policy == null -> ModelPatchResult.Invalid(policyProblem(body))
            else -> ModelPatchResult.Valid(mapOf(provider to policy), resetAll = false)
        }
    }

    private suspend fun parsePreset(
        preset: String,
        body: JsonObject,
        opened: DesktopService,
    ): ModelPatchResult {
        val mode = parseMode(preset)?.takeIf { it == ModelServeMode.ALL || it == ModelServeMode.LATEST }
        val explicitKeys = optionalStringList(body, "provider_keys")
        val hasExplicit = "provider_keys" in body && body["provider_keys"] !is JsonNull
        return when {
            mode == null -> ModelPatchResult.Invalid("preset must be `all` or `latest`")
            explicitKeys == null -> ModelPatchResult.Invalid("`provider_keys` must be an array of provider keys")
            mode == ModelServeMode.LATEST && !hasExplicit -> ModelPatchResult.Valid(emptyMap(), resetAll = true)
            else -> {
                val keys = if (hasExplicit) explicitKeys else activeKeys(opened)
                ModelPatchResult.Valid(keys.associateWith { ProviderModelPolicy(mode) }, resetAll = !hasExplicit)
            }
        }
    }

    private suspend fun activeKeys(opened: DesktopService): List<String> {
        val lineup = opened.lineup()
        val regular = lineup.providers.map { it.key }
        val desktop = lineup.desktopOnly.map { it.key }
        val leftOut = lineup.leftOut.map { it.provider }
        return (regular + desktop + leftOut).distinct()
    }

    private fun parseMultiProvider(element: JsonElement): ModelPatchResult {
        val map = element as? JsonObject ?: return ModelPatchResult.Invalid("`providers` must be a JSON object")
        val updates = LinkedHashMap<String, ProviderModelPolicy>()
        var error: String? = null
        for ((provider, raw) in map) {
            val obj = raw as? JsonObject
            val policy = obj?.let(::parseProviderPolicy)
            when {
                obj == null -> error = "provider `$provider` policy must be a JSON object"
                policy == null -> error = "provider `$provider`: ${policyProblem(obj)}"
                else -> updates[provider] = policy
            }
            if (error != null) break
        }
        return error?.let(ModelPatchResult::Invalid) ?: ModelPatchResult.Valid(updates, resetAll = false)
    }

    private fun parseProviderPolicy(obj: JsonObject): ProviderModelPolicy? {
        val mode = JsonScalars.str(obj, "mode")?.let(::parseMode) ?: return null
        val enabled = optionalStringList(obj, "enabled_ids")
        val disabled = optionalStringList(obj, "disabled_ids")
        return if (enabled == null || disabled == null) {
            null
        } else {
            when (mode) {
                ModelServeMode.CUSTOM ->
                    if (obj["enabled_ids"] is JsonArray) ProviderModelPolicy(mode, enabled, disabled) else null
                ModelServeMode.LATEST -> ProviderModelPolicy(mode, enabled, disabled)
                ModelServeMode.ALL -> ProviderModelPolicy(mode, disabledIds = disabled)
                ModelServeMode.NONE -> ProviderModelPolicy(mode)
            }
        }
    }

    /** Why [parseProviderPolicy] made no policy of [obj]. */
    private fun policyProblem(obj: JsonObject): String {
        val custom = JsonScalars.str(obj, "mode")?.let(::parseMode) == ModelServeMode.CUSTOM
        return if (custom && obj["enabled_ids"] !is JsonArray) CUSTOM_NEEDS_IDS_MSG else INVALID_MODE_MSG
    }

    private fun optionalStringList(obj: JsonObject, key: String): List<String>? =
        if (key !in obj || obj[key] is JsonNull) emptyList() else parseStringList(obj[key])

    private fun parseMode(raw: String): ModelServeMode? = when (raw.trim().lowercase()) {
        ModelServeMode.ALL.wire -> ModelServeMode.ALL
        ModelServeMode.LATEST.wire -> ModelServeMode.LATEST
        ModelServeMode.NONE.wire -> ModelServeMode.NONE
        ModelServeMode.CUSTOM.wire -> ModelServeMode.CUSTOM
        else -> null
    }

    private fun parseStringList(element: JsonElement?): List<String>? {
        val arr = element as? JsonArray ?: return null
        val strings = arr.mapNotNull { item -> (item as? JsonPrimitive)?.takeIf { it.isString }?.content }
        return strings.takeIf { it.size == arr.size }
    }
}

internal sealed class ModelPatchResult {
    data class Valid(
        val updates: Map<String, ProviderModelPolicy>,
        val resetAll: Boolean,
    ) : ModelPatchResult()

    data class Invalid(val reason: String) : ModelPatchResult()
}

private const val INVALID_MODE_MSG =
    "mode must be `all`, `latest`, `none` or `custom`, and `enabled_ids` / `disabled_ids` arrays of model ids"

private const val CUSTOM_NEEDS_IDS_MSG = "mode `custom` needs `enabled_ids`, an array of the model ids to serve"
