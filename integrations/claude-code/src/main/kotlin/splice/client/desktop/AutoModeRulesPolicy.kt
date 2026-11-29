// Validation for Claude Desktop's `autoModeRules` 3P policy object and Claude Code's `~/.claude/settings.json`
// `autoMode` block: allow, soft_deny, hard_deny, environment (lists of trimmed non-empty strings) and classifyAllShell
// (boolean), capped at Desktop's 16,384-character serialized JSON limit.
package splice.client.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Maximum serialized JSON length Claude Desktop's 3P schema accepts for `autoModeRules`. */
public const val AUTO_MODE_RULES_MAX_CHARS: Int = 16_384

/** Validates `autoModeRules` payloads against Claude Desktop's exact 3P schema. */
internal object AutoModeRulesPolicy {
    private const val CLASSIFY_ALL_SHELL = "classifyAllShell"
    private val listKeys: Set<String> = setOf("allow", "soft_deny", "hard_deny", "environment")
    private val allowedKeys: Set<String> = listKeys + CLASSIFY_ALL_SHELL

    /** Why [value] is not a valid `autoModeRules` object, or null when valid. */
    fun refusal(value: JsonElement): String? {
        val held = value as? JsonObject ?: return "expected an object of auto mode rules"
        val unknown = held.keys.firstOrNull { it !in allowedKeys }
        val entryError = if (unknown == null) {
            held.entries.firstNotNullOfOrNull { (key, part) -> partRefusal(key, part) }
        } else {
            null
        }
        val serializedLen = held.toString().length
        return when {
            unknown != null -> "$unknown is not an auto mode rule setting (allowed: ${allowedKeys.joinToString(", ")})"
            entryError != null -> entryError
            serializedLen > AUTO_MODE_RULES_MAX_CHARS ->
                "autoModeRules exceeds the $AUTO_MODE_RULES_MAX_CHARS character limit ($serializedLen chars)"
            else -> null
        }
    }

    private fun partRefusal(key: String, part: JsonElement): String? = when (key) {
        CLASSIFY_ALL_SHELL -> {
            val bool = (part as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (bool == null) "$key: expected true or false" else null
        }
        else -> listRefusal(key, part)
    }

    private fun listRefusal(key: String, part: JsonElement): String? {
        val arr = part as? JsonArray ?: return "$key: expected a list of rule strings"
        val bad = arr.firstOrNull { entry ->
            val str = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content
            str == null || str.isBlank() || str != str.trim()
        }
        return if (bad != null) "$key: each rule must be a trimmed non-empty string" else null
    }
}
