// Request body parsing and validation for `PATCH /api/gateway/models` and `PATCH /api/gateway/defaults`.
package splice.app.control.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.app.desktop.DesktopService
import splice.app.desktop.catalog.ModelServeMode
import splice.app.desktop.catalog.ProviderModelPolicy
import splice.core.config.Knob
import splice.core.util.JsonScalars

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
            policy == null -> ModelPatchResult.Invalid(INVALID_MODE_MSG)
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
                policy == null -> error = "provider `$provider`: $INVALID_MODE_MSG"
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
                    if ("enabled_ids" in obj) ProviderModelPolicy(mode, enabled, disabled) else null
                ModelServeMode.LATEST -> ProviderModelPolicy(mode, enabled, disabled)
                ModelServeMode.ALL -> ProviderModelPolicy(mode, disabledIds = disabled)
                ModelServeMode.NONE -> ProviderModelPolicy(mode)
            }
        }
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

private class DefaultsBuilder {
    private var hasTerminal = false
    private var terminalModel: String? = null
    private var hasDesktop = false
    private var desktopModel: String? = null
    private val knobs = LinkedHashMap<String, KnobInput>()

    fun applyField(key: String, value: JsonElement): String? = when (key) {
        "terminal_starting_model" -> applyModelField(value, key, terminal = true)
        "desktop_starting_model" -> applyModelField(value, key, terminal = false)
        "effort" -> applyOptionalKnob(Knob.EFFORT.key, key, value)
        "reasoning_summary" -> applyStringKnob(Knob.SUMMARY.key, key, value)
        "show_reasoning" -> applyStringKnob(Knob.SHOW_REASONING.key, key, value)
        "replay_reasoning" -> applyBoolKnob(Knob.REPLAY_REASONING.key, key, value)
        "mirror_reasoning" -> applyBoolKnob(Knob.MIRROR_REASONING.key, key, value)
        else -> "unknown gateway default `$key`"
    }

    fun build(): DefaultsParse.Valid =
        DefaultsParse.Valid(hasTerminal, terminalModel, hasDesktop, desktopModel, knobs)

    private fun applyModelField(value: JsonElement, name: String, terminal: Boolean): String? {
        val parsed = parseOptionalString(value)
        return if (parsed == null) {
            "`$name` must be a string or null"
        } else {
            if (terminal) {
                hasTerminal = true
                terminalModel = parsed.value
            } else {
                hasDesktop = true
                desktopModel = parsed.value
            }
            null
        }
    }

    private fun applyOptionalKnob(knobKey: String, name: String, value: JsonElement): String? {
        val parsed = parseOptionalString(value)
        return if (parsed == null) {
            "`$name` must be a string or null"
        } else {
            knobs[knobKey] = parsed.value?.let(KnobInput::Text) ?: KnobInput.Clear
            null
        }
    }

    private fun applyStringKnob(knobKey: String, name: String, value: JsonElement): String? {
        val text = parseRequiredString(value)
        return if (text == null) {
            "`$name` must be a string"
        } else {
            knobs[knobKey] = KnobInput.Text(text)
            null
        }
    }

    private fun applyBoolKnob(knobKey: String, name: String, value: JsonElement): String? {
        val flag = parseBoolean(value)
        return if (flag == null) {
            "`$name` must be a boolean"
        } else {
            knobs[knobKey] = KnobInput.Flag(flag)
            null
        }
    }

    private fun parseOptionalString(element: JsonElement): OptionalString? = when (element) {
        is JsonNull -> OptionalString(null)
        is JsonPrimitive -> if (element.isString) OptionalString(element.content.trim().ifEmpty { null }) else null
        is JsonObject, is JsonArray -> null
    }

    private fun parseRequiredString(element: JsonElement): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseBoolean(element: JsonElement): Boolean? =
        (element as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
}

private data class OptionalString(val value: String?)

internal sealed class KnobInput {
    data object Clear : KnobInput()
    data class Text(val value: String) : KnobInput()
    data class Flag(val value: Boolean) : KnobInput()
}

internal sealed class ModelPatchResult {
    data class Valid(
        val updates: Map<String, ProviderModelPolicy>,
        val resetAll: Boolean,
    ) : ModelPatchResult()

    data class Invalid(val reason: String) : ModelPatchResult()
}

internal sealed class DefaultsParse {
    data class Valid(
        val hasTerminalModel: Boolean,
        val terminalModel: String?,
        val hasDesktopModel: Boolean,
        val desktopModel: String?,
        val knobs: Map<String, KnobInput>,
    ) : DefaultsParse()

    data class Invalid(val reason: String) : DefaultsParse()
}

private const val INVALID_MODE_MSG =
    "mode must be `all`, `latest`, or `none` (with optional `enabled_ids` / `disabled_ids` arrays)"
