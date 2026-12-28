// Choose the active conversation once, before computing the session identity, tool mappings or ACP pages.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

internal object DoorOpeningHandoff {
    /** A client can resend its archive on a model switch. Only a summary replaces earlier turns.
     * A bare boundary, an assistant quoting the marker and a tool returning a transcript do not. */
    fun active(messages: List<JsonObject>): List<JsonObject> {
        val start = messages.indexOfLast(::isSummary)
        return if (start <= 0) messages else messages.drop(start)
    }

    private fun isSummary(message: JsonObject): Boolean {
        val content = message[ASK_CONTENT] ?: return false
        if (JsonScalars.str(message, ASK_ROLE) != "user") return false
        val marked = message["isCompactSummary"] == JsonPrimitive(true)
        if (content is JsonPrimitive) return summaryText(JsonScalars.str(content), marked)
        return (content as? JsonArray).orEmpty().filterIsInstance<JsonObject>().any { block ->
            JsonScalars.str(block, ASK_TYPE) == ASK_TEXT && summaryText(JsonScalars.str(block, ASK_TEXT), marked)
        }
    }

    private fun summaryText(text: String?, marked: Boolean): Boolean {
        if (text.isNullOrBlank()) return false
        if (marked) return true
        // Claude may prepend context reminders to the summary in the same text block.
        var rest = text.trimStart()
        while (rest.startsWith("<system-reminder>")) {
            rest = rest.substringAfter("</system-reminder>", "").trimStart()
        }
        return rest.startsWith(COMPACT_SUMMARY_OPENING)
    }

    fun systemPrefix(system: String?): String? =
        system?.takeIf { it.isNotBlank() }?.let { "System instructions:\n$it" }

    fun history(earlier: List<String>): String? =
        earlier.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = "Conversation so far:\n\n")
}

private const val COMPACT_SUMMARY_OPENING =
    "This session is being continued from a previous conversation that ran out of context."
