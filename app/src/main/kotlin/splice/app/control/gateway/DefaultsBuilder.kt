package splice.app.control.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.config.Knob

internal class DefaultsBuilder {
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
