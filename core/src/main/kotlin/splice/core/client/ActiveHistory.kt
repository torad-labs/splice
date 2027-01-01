package splice.core.client

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** Select the client's active transcript without rewriting any of the retained messages. */
public class ActiveHistory {
    /** A client can resend its archive on a model switch. Only a summary replaces earlier turns.
     * A bare boundary, an assistant quoting the marker and a tool returning a transcript do not. */
    public fun project(request: JsonObject): JsonObject {
        val messages = request["messages"] as? JsonArray ?: return request
        val start = messages.indexOfLast { it is JsonObject && isSummary(it) }
        if (start <= 0) return request
        return JsonObject(request + ("messages" to JsonArray(messages.drop(start))))
    }

    private fun isSummary(message: JsonObject): Boolean {
        val content = message["content"] ?: return false
        if (JsonScalars.str(message, "role") != "user") return false
        val marked = message["isCompactSummary"] == JsonPrimitive(true)
        val texts = when (content) {
            is JsonPrimitive -> listOfNotNull(JsonScalars.str(content))
            is JsonArray -> textBlocks(content, marked)
            is JsonObject -> emptyList()
        }
        if (marked) return texts.any { it.isNotBlank() }
        // A pasted transcript after the user's own words is a quote, not a new conversation.
        return texts.asSequence().map(::withoutReminders).firstOrNull { it.isNotBlank() }
            ?.startsWith(COMPACT_SUMMARY_OPENING) == true
    }

    // Only an explicitly marked summary can carry an image. Ignore it for detection only.
    // A tool callback or any other block disqualifies the entire message as a boundary.
    private fun textBlocks(content: JsonArray, marked: Boolean): List<String> = content.mapNotNull { element ->
        val block = element as? JsonObject ?: return emptyList()
        when (JsonScalars.str(block, "type")) {
            "text" -> JsonScalars.strIfString(block["text"])
            "image" -> if (marked) null else return emptyList()
            else -> return emptyList()
        }
    }

    private fun withoutReminders(text: String): String {
        var rest = text.trimStart()
        while (rest.startsWith("<system-reminder>") && "</system-reminder>" in rest) {
            rest = rest.substringAfter("</system-reminder>").trimStart()
        }
        return rest
    }
}

public const val COMPACT_SUMMARY_OPENING: String =
    "This session is being continued from a previous conversation that ran out of context."
