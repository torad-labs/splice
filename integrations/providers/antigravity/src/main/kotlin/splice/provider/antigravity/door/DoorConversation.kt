package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/**
 * One interpretation of the active Messages transcript, shared by the session, tool and prompt paths.
 * Desktop can keep, replace or omit environment messages between any two speakers. They describe
 * the turn, but do not speak, take a turn, or acknowledge a tool call.
 */
internal data class DoorConversation(
    val dialogue: List<JsonObject>,
    val history: List<JsonObject>,
    val turnLength: Int,
    val input: JsonElement,
    val context: List<JsonElement>,
    val continuation: Boolean,
)

internal class DoorConversationReader {
    fun from(active: JsonObject): DoorConversation? {
        val entries = (active["messages"] as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>().flatMap(::turnsOf)
        val dialogue = mutableListOf<JsonObject>()
        var turnLength = 0
        var lastSpeaker = -1
        var previousSpeaker = -1
        for ((index, entry) in entries.withIndex()) {
            val role = JsonScalars.str(entry, ASK_ROLE)
            if (!speaker(role, entry[ASK_CONTENT])) continue
            previousSpeaker = lastSpeaker
            lastSpeaker = index
            dialogue.add(entry)
            // Tool callbacks still belong to the request that started the work.
            if (startsTurn(role, entry[ASK_CONTENT])) turnLength = dialogue.size
        }
        val speaker = dialogue.lastOrNull() ?: return null
        // A response prefix is part of the history to continue, never another user command.
        val continuation = JsonScalars.str(speaker, ASK_ROLE) == ASK_ASSISTANT
        val input = if (continuation) {
            JsonPrimitive("Continue the partial assistant answer without repeating its prefix.")
        } else {
            speaker.getValue(ASK_CONTENT)
        }
        val notes = entries.subList(previousSpeaker + 1, entries.size).mapNotNull(::context)
        val history = buildList {
            addAll(entries.subList(0, previousSpeaker + 1))
            if (continuation) add(speaker)
        }
        val length = turnLength.takeIf { it > 0 } ?: dialogue.size
        return DoorConversation(dialogue, history, length, input, notes, continuation)
    }

    /**
     * Desktop folds "Send now" into the preceding user record when no assistant text separated
     * the two. Recover the original turn boundaries before identity, receipts or delivery.
     * The join adds one LF to the previous text. Keep the interruption notice with the correction
     * so a fresh owner also knows which work ended. A quote inside prose or tool data is opaque.
     */
    private fun turnsOf(entry: JsonObject): List<JsonObject> {
        val blocks = entry[ASK_CONTENT] as? JsonArray ?: return listOf(entry)
        if (JsonScalars.str(entry, ASK_ROLE) != ASK_USER || callback(blocks)) return listOf(entry)
        var start = 0
        val turns = mutableListOf<JsonObject>()
        for (index in 1 until blocks.lastIndex) {
            val content = interrupted(blocks, start, index) ?: continue
            turns.add(JsonObject(entry + (ASK_CONTENT to content)))
            start = index
        }
        if (start == 0) return listOf(entry)
        turns.add(JsonObject(entry + (ASK_CONTENT to JsonArray(blocks.drop(start)))))
        return turns
    }

    private fun interrupted(blocks: JsonArray, start: Int, index: Int): JsonArray? {
        if (!isBoundary(blocks[index])) return null
        val prior = blocks[index - 1] as? JsonObject ?: return null
        val text = JsonScalars.str(prior, ASK_TEXT) ?: return null
        if (JsonScalars.str(prior, ASK_TYPE) != ASK_TEXT || !text.endsWith('\n')) return null
        val end = JsonObject(prior + (ASK_TEXT to JsonPrimitive(text.dropLast(1))))
        return JsonArray(blocks.subList(start, index - 1) + end).takeIf { hasContent(it, ASK_USER) }
    }

    private fun isBoundary(block: JsonElement): Boolean {
        val note = block as? JsonObject ?: return false
        return JsonScalars.str(note, ASK_TYPE) == ASK_TEXT && JsonScalars.str(note, ASK_TEXT) in interruptions
    }

    private val interruptions = setOf(
        "[This turn ended before it finished.]\n",
        "[Request interrupted by user]\n",
        "[Request interrupted by user for tool use]\n",
    )

    private fun context(entry: JsonObject): JsonElement? = when (JsonScalars.str(entry, ASK_ROLE)) {
        "system", "developer" -> entry[ASK_CONTENT]
        else -> null
    }

    private fun speaker(role: String?, content: JsonElement?): Boolean =
        (role == ASK_USER || role == ASK_ASSISTANT) && hasContent(content, role)

    private fun startsTurn(role: String?, content: JsonElement?): Boolean = role == ASK_USER && !callback(content)

    private fun callback(content: JsonElement?): Boolean = (content as? JsonArray).orEmpty().any {
        val block = it as? JsonObject
        JsonScalars.str(block, ASK_TYPE) == "tool_result" && JsonScalars.str(block, "tool_use_id") != null
    }

    private fun hasContent(content: JsonElement?, role: String?): Boolean = when (content) {
        is JsonPrimitive -> !JsonScalars.str(content).isNullOrBlank()
        is JsonArray -> content.any { block ->
            val item = block as? JsonObject ?: return@any false
            when (JsonScalars.str(item, ASK_TYPE)) {
                ASK_TEXT -> !JsonScalars.str(item, ASK_TEXT).isNullOrBlank()
                "image", "document", "tool_result" -> true
                "tool_use" -> role == ASK_ASSISTANT
                else -> false
            }
        }
        null, is JsonObject -> false
    }
}
