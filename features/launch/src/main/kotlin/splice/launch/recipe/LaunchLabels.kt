package splice.launch.recipe

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.HandledFailures
import splice.launch.LaunchModSettings
import splice.launch.ModsOff
import java.nio.charset.CharacterCodingException

internal data class ValidatedLaunchLabels(val settings: LaunchModSettings, val warnings: List<String>)

/** One label a launch was given: its name, and its value or null when the caller's word held none. */
public data class LaunchLabel(val name: String, val value: String?)

/** The Mods v2 label contract: validate once before a label can enter daemon state or reach a reader. */
public object LaunchLabels {
    private val keyShape = Regex("[A-Z][A-Z0-9_]{0,31}")
    private val rowKey = Regex(keyShape.pattern.lowercase())
    private val readableName = Regex("[A-Za-z0-9_]*")

    /** Mod rows use the normalized lowercase form of the same labels supplied at launch. */
    public fun validRow(labels: JsonObject): Boolean = labels.size <= MAX_LABELS && labels.all { (key, value) ->
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }
        rowKey.matches(key) && text != null && validValue(text.content)
    }

    /** The shim's `NAME=value` words. */
    internal fun formLabels(words: List<String>): List<LaunchLabel> = words.map { word ->
        LaunchLabel(word.substringBefore('='), word.substringAfter('=').takeIf { '=' in word })
    }

    internal fun jsonLabels(body: JsonObject?): List<LaunchLabel> = (body?.get("labels") as? JsonObject).orEmpty()
        .mapNotNull { (name, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.let { LaunchLabel(name, it.content) }
        }

    internal fun read(input: LaunchCallerAmbient): ValidatedLaunchLabels {
        val labels = mutableMapOf<String, String>()
        val warnings = input.labels.mapNotNull { offer(it, labels) }
        return ValidatedLaunchLabels(LaunchModSettings(labels.toMap(), modsOff(input.modsOff)), warnings)
    }

    private fun offer(label: LaunchLabel, labels: MutableMap<String, String>): String? {
        val value = label.value.orEmpty()
        val reason = rejection(label, value, labels)
        if (reason == null) {
            labels[label.name.lowercase()] = value
            return null
        }
        val name = label.name.takeIf(readableName::matches)?.let { "SPLICE_LABEL_$it" }
            ?: "malformed SPLICE_LABEL_ name"
        return "ignoring $name: $reason"
    }

    private fun rejection(label: LaunchLabel, value: String, labels: Map<String, String>): String? = when {
        !keyShape.matches(label.name) || label.value == null ->
            "expected an uppercase key starting with a letter, 1–32 characters"
        !validValue(value) -> "expected at most $MAX_LABEL_BYTES UTF-8 bytes and no control characters"
        label.name.lowercase() in labels -> "duplicate key"
        labels.size == MAX_LABELS -> "only $MAX_LABELS labels fit on a session"
        else -> null
    }

    private fun validValue(value: String): Boolean = try {
        value.length <= MAX_LABEL_BYTES && !value.any(Char::isISOControl) &&
            value.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_LABEL_BYTES
    } catch (failure: CharacterCodingException) {
        HandledFailures.record("launch_labels.encode_utf8", failure)
        false
    }

    private fun modsOff(raw: String?): ModsOff =
        if (raw?.trim() == "1") {
            ModsOff(all = true)
        } else {
            ModsOff(names = raw.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet())
        }

    // why: labels repeat in mod events and session rows; cap each value's wire size, not its character count.
    private const val MAX_LABEL_BYTES = 256

    // why: cap the whole label map even when a launch supplies many valid, distinct keys.
    private const val MAX_LABELS = 16
}
