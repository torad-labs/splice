// Choose the active conversation once, before computing the session identity, tool mappings or ACP pages.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

public class DoorOpeningHandoff {
    private val userWrapperBlocks = Regex(
        """<system-reminder>[\s\S]*?</system-reminder>|""" +
            """<local-command-(?:caveat|stdout|stderr)>[\s\S]*?</local-command-(?:caveat|stdout|stderr)>|""" +
            """\[Request interrupted by user(?: for tool use)?]""",
    )
    private val excessBlankLines = Regex("""\n{3,}""")

    /** Strips client-injected reminder, local-command, and interruption wrappers from user text sent to agy. */
    public fun cleanUserText(text: String): String =
        text.replace(userWrapperBlocks, "").replace(excessBlankLines, "\n\n").trim()

    /** A client can resend its archive on a model switch. Only a summary replaces earlier turns.
     * A bare boundary, an assistant quoting the marker and a tool returning a transcript do not. */
    public fun active(request: JsonObject): JsonObject {
        val messages = request["messages"] as? JsonArray ?: return request
        val start = messages.indexOfLast { it is JsonObject && isSummary(it) }
        if (start <= 0) return request
        return JsonObject(request + ("messages" to JsonArray(messages.drop(start))))
    }

    internal fun isSummaryMessage(message: JsonObject): Boolean = isSummary(message)

    private fun isSummary(message: JsonObject): Boolean {
        val content = message[ASK_CONTENT] ?: return false
        if (JsonScalars.str(message, ASK_ROLE) != "user") return false
        val marked = message["isCompactSummary"] == JsonPrimitive(true)
        val texts = when (content) {
            is JsonPrimitive -> listOfNotNull(JsonScalars.str(content))
            is JsonArray -> textBlocks(content)
            is JsonObject -> emptyList()
        }
        if (marked) return texts.any { cleanUserText(it).isNotBlank() }
        // A pasted transcript after the user's own words is a quote, not a new conversation.
        return texts.asSequence().map(::cleanUserText).firstOrNull { it.isNotBlank() }
            ?.startsWith(COMPACT_SUMMARY_OPENING) == true
    }

    private fun textBlocks(content: JsonArray): List<String> = content.map { element ->
        val block = element as? JsonObject ?: return emptyList()
        if (JsonScalars.str(block, ASK_TYPE) != ASK_TEXT) return emptyList()
        JsonScalars.str(block, ASK_TEXT).orEmpty()
    }

    internal fun systemPrefix(system: String?): String? =
        system?.takeIf { it.isNotBlank() }?.let { "System instructions:\n$it" }

    internal fun history(earlier: List<String>): String? =
        earlier.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = "Conversation so far:\n\n")
}

private const val COMPACT_SUMMARY_OPENING =
    "This session is being continued from a previous conversation that ran out of context."
