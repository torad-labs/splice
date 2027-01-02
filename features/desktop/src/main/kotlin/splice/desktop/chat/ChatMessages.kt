// NEW: any-harness. The messages of a Chat Completions request as Messages writes a conversation: `system` and
// `developer` messages become the system prompt, a `tool` message becomes the tool result its call is answered by,
// and an assistant's `tool_calls` become the tool uses of its message. Neighbouring messages of one role are one
// message, since Messages takes turns and a harness sends a tool's results one message each.
package splice.desktop.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars

/** The conversation of a request, or why it cannot be carried. */
internal sealed class ChatTurns {
    data class Read(val system: JsonArray, val messages: JsonArray) : ChatTurns()
    data class Refused(val why: String) : ChatTurns()
}

/** The blocks one message's content is, or why a part of it cannot be carried. */
internal sealed class ChatBlocks {
    data class Read(val blocks: List<JsonObject>) : ChatBlocks()
    data class Refused(val why: String) : ChatBlocks()
}

internal class ChatMessages {
    private val json = SpliceJson.ignoreUnknown

    fun read(given: JsonElement?): ChatTurns {
        val listed = given as? JsonArray
        if (listed.isNullOrEmpty()) return ChatTurns.Refused("`messages` is empty: a turn needs one message at least")
        val system = ArrayList<JsonObject>()
        val turns = SpokenTurns()
        listed.forEach { entry ->
            val message = entry as? JsonObject
            val role = JsonScalars.str(message, "role").orEmpty()
            val blocks = when (val read = blocks(message, role)) {
                is ChatBlocks.Refused -> return ChatTurns.Refused(read.why)
                is ChatBlocks.Read -> read.blocks
            }
            if (role in SYSTEM_ROLES) system += blocks else turns.add(role == CHAT_ASSISTANT, blocks)
        }
        val messages = turns.messages()
        if (messages.isEmpty()) return ChatTurns.Refused("`messages` holds no user message: a turn needs one")
        return ChatTurns.Read(JsonArray(system), messages)
    }

    private fun blocks(message: JsonObject?, role: String): ChatBlocks = when (role) {
        "system", "developer", "user" -> parts(message?.get(CONTENT))
        CHAT_ASSISTANT -> when (val said = parts(message?.get(CONTENT))) {
            is ChatBlocks.Refused -> said
            is ChatBlocks.Read -> ChatBlocks.Read(said.blocks + calls(message?.get("tool_calls")))
        }
        "tool" -> result(message)
        else -> ChatBlocks.Refused("a message of role `${role.take(CHAT_NAME_CHARS)}` is not carried")
    }

    /** A message's content, a string or a list of parts, as text and image blocks. Empty text is no block. */
    private fun parts(content: JsonElement?): ChatBlocks {
        if (content is JsonPrimitive) return ChatBlocks.Read(listOfNotNull(text(JsonScalars.str(content))))
        val listed = content as? JsonArray ?: return ChatBlocks.Read(emptyList())
        val blocks = listed.mapNotNull { entry ->
            val part = entry as? JsonObject
            when (val kind = JsonScalars.str(part, "type").orEmpty()) {
                "text" -> text(JsonScalars.str(part, "text"))
                "image_url" -> image(JsonScalars.str(part?.get("image_url") as? JsonObject, "url").orEmpty())
                    ?: return ChatBlocks.Refused("an `image_url` part carries no URL")
                else -> return ChatBlocks.Refused(
                    "a content part of type `${kind.take(CHAT_NAME_CHARS)}` is not carried: the gateway takes " +
                        "`text` and `image_url` parts",
                )
            }
        }
        return ChatBlocks.Read(blocks)
    }

    private fun text(said: String?): JsonObject? {
        if (said.isNullOrEmpty()) return null
        return buildJsonObject {
            put("type", "text")
            put("text", said)
        }
    }

    /** An image a message points at: the bytes of a `data:` URL, or the URL for the provider to fetch. */
    private fun image(url: String): JsonObject? {
        if (url.isBlank()) return null
        val inline = DATA_URL.matchEntire(url)
        return buildJsonObject {
            put("type", "image")
            put(
                "source",
                buildJsonObject {
                    if (inline == null) {
                        put("type", "url")
                        put("url", url)
                    } else {
                        put("type", "base64")
                        put("media_type", inline.groupValues[1])
                        put("data", inline.groupValues[2])
                    }
                },
            )
        }
    }

    private fun calls(given: JsonElement?): List<JsonObject> =
        (given as? JsonArray).orEmpty().mapNotNull { entry ->
            val call = entry as? JsonObject
            val function = call?.get("function") as? JsonObject
            val name = JsonScalars.str(function, "name") ?: return@mapNotNull null
            buildJsonObject {
                put("type", "tool_use")
                put("id", JsonScalars.str(call, "id").orEmpty())
                put("name", name)
                put("input", input(JsonScalars.str(function, "arguments")))
            }
        }

    /** A tool call's arguments as the object Messages carries them as. A client replays what a model wrote, which is
     *  not always JSON: what is not an object rides under one key, so the conversation it is part of still runs. */
    private fun input(arguments: String?): JsonObject {
        if (arguments.isNullOrBlank()) return JsonObject(emptyMap())
        return JsonScalars.objectOrNull(json, arguments) ?: buildJsonObject { put("arguments", arguments) }
    }

    private fun result(message: JsonObject?): ChatBlocks {
        val said = when (val read = parts(message?.get(CONTENT))) {
            is ChatBlocks.Refused -> return read
            is ChatBlocks.Read -> read.blocks
        }
        val block = buildJsonObject {
            put("type", "tool_result")
            put("tool_use_id", JsonScalars.str(message, "tool_call_id").orEmpty())
            put(CONTENT, JsonArray(said))
        }
        return ChatBlocks.Read(listOf(block))
    }
}

/** A conversation as it is gathered: each speaker's blocks, with neighbouring messages of one speaker as one. */
private class SpokenTurns {
    private val turns = ArrayList<Pair<Boolean, List<JsonObject>>>()

    /** [blocks] said by the assistant ([answering]) or to it; blocks that say nothing open no turn. */
    fun add(answering: Boolean, blocks: List<JsonObject>) {
        val last = turns.lastOrNull()
        if (last?.first == answering) {
            turns[turns.lastIndex] = answering to last.second + blocks
        } else if (blocks.isNotEmpty()) {
            turns += answering to blocks
        }
    }

    fun messages(): JsonArray = JsonArray(
        turns.map { (answering, blocks) ->
            buildJsonObject {
                put("role", if (answering) CHAT_ASSISTANT else "user")
                put(CONTENT, JsonArray(blocks))
            }
        },
    )
}

// The roles whose messages are instructions to the model, not turns of the conversation.
private val SYSTEM_ROLES = setOf("system", "developer")

// `data:image/png;base64,<bytes>`, the way a Chat Completions client sends an image it holds.
private val DATA_URL = Regex("""^data:([\w.+-]+/[\w.+-]+);base64,(.+)$""", RegexOption.DOT_MATCHES_ALL)

// why: a client's own name for a thing goes into a refusal it reads; a name is a few characters, never a body.
private const val CHAT_NAME_CHARS = 40

// The field a Chat message and a Messages turn both keep what was said in.
private const val CONTENT = "content"
