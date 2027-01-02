// NEW: any-harness. A turn's streamed answer, which the gateway writes as Messages events, said as Chat Completions
// chunks. One instance reads one stream, event by event, and says what each event is worth to a Chat Completions
// client:
//
//   message_start                 the first chunk, naming the assistant
//   text_delta                    a `content` delta
//   thinking_delta                a `reasoning_content` delta, the field OpenAI-compatible clients read thinking from
//   a tool_use block opening      a `tool_calls` delta naming the call; its input_json_delta the arguments after it
//   the message's delta           nothing yet: the stop reason and the counts are kept for the end
//   the message's stop            the chunk with `finish_reason`, the usage chunk where asked for, and `[DONE]`
//   error                         the error as one event's data, which OpenAI's SDKs raise, and nothing after it
//
// A stream that ends without its stop says no `finish_reason` and no `[DONE]`: a client must be able to tell an
// answer that broke from one that finished, so nothing here invents an ending. The event names are the enum's own
// (MessagesEvent), so no literal of the terminal frames lives outside the emitter that writes them.
package splice.desktop.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

/** The events of a Messages stream, each by the name it is sent under: the enum's own, in lower case. */
internal enum class MessagesEvent {
    MESSAGE_START,
    CONTENT_BLOCK_START,
    CONTENT_BLOCK_DELTA,
    CONTENT_BLOCK_STOP,
    MESSAGE_DELTA,
    MESSAGE_STOP,
    PING,
    ERROR,
    ;

    val wire: String = name.lowercase()
}

/** Why a Messages answer stopped, where Chat Completions has a word of its own for it; every other reason is `stop`. */
internal enum class MessagesStop(val chat: String) {
    TOOL_USE("tool_calls"),
    MAX_TOKENS("length"),
    REFUSAL("content_filter"),
    ;

    val wire: String = name.lowercase()
}

internal class ChatChunks(private val model: String, private val usage: Boolean, private val created: Long) {
    private val counts = CompletionUsage()
    private val errors = ChatErrors()
    private val callOf = HashMap<String, Int>()
    private var id = CHAT_ID_PREFIX
    private var finish: String? = null

    /** Whether the answer has said its last: its stop, or an error. Nothing is written after it. */
    var ended: Boolean = false
        private set

    /** What [event], one event's data, is worth to the client: the data of each chunk to send, in order. */
    fun of(event: JsonObject): List<String> {
        if (ended) return emptyList()
        val kind = JsonScalars.str(event, "type")
        return said(MessagesEvent.entries.firstOrNull { it.wire == kind }, event)
    }

    private fun said(kind: MessagesEvent?, event: JsonObject): List<String> = when (kind) {
        MessagesEvent.MESSAGE_START -> started(event["message"] as? JsonObject)
        MessagesEvent.CONTENT_BLOCK_START -> opened(event)
        MessagesEvent.CONTENT_BLOCK_DELTA -> moved(event)
        MessagesEvent.MESSAGE_DELTA -> emptyList<String>().also { ending(event) }
        MessagesEvent.MESSAGE_STOP -> stopped()
        MessagesEvent.ERROR -> failed(event)
        MessagesEvent.CONTENT_BLOCK_STOP, MessagesEvent.PING, null -> emptyList()
    }

    private fun started(message: JsonObject?): List<String> {
        JsonScalars.str(message, "id")?.let { id = CHAT_ID_PREFIX + it }
        counts.read(message?.get("usage") as? JsonObject)
        val opening = buildJsonObject {
            put("role", CHAT_ASSISTANT)
            put("content", "")
        }
        return listOf(chunk(opening))
    }

    private fun opened(event: JsonObject): List<String> {
        val block = event["content_block"] as? JsonObject
        if (JsonScalars.str(block, "type") != "tool_use") return emptyList()
        val at = callOf.size
        callOf[JsonScalars.str(event, CHUNK_INDEX).orEmpty()] = at
        val named = buildJsonObject {
            put(CHUNK_INDEX, at)
            put("id", JsonScalars.str(block, "id").orEmpty())
            put("type", "function")
            put(
                "function",
                buildJsonObject {
                    put("name", JsonScalars.str(block, "name").orEmpty())
                    put("arguments", "")
                },
            )
        }
        return listOf(chunk(buildJsonObject { put("tool_calls", JsonArray(listOf(named))) }))
    }

    private fun moved(event: JsonObject): List<String> {
        val delta = event["delta"] as? JsonObject
        val said = when (JsonScalars.str(delta, "type")) {
            "text_delta" -> JsonScalars.str(delta, "text")?.let { buildJsonObject { put("content", it) } }
            "thinking_delta" ->
                JsonScalars.str(delta, "thinking")?.let { buildJsonObject { put("reasoning_content", it) } }
            "input_json_delta" -> arguments(event, JsonScalars.str(delta, "partial_json"))
            else -> null
        }
        return listOfNotNull(said?.let(::chunk))
    }

    private fun arguments(event: JsonObject, part: String?): JsonObject? {
        val at = callOf[JsonScalars.str(event, CHUNK_INDEX).orEmpty()]
        if (at == null || part.isNullOrEmpty()) return null
        val more = buildJsonObject {
            put(CHUNK_INDEX, at)
            put("function", buildJsonObject { put("arguments", part) })
        }
        return buildJsonObject { put("tool_calls", JsonArray(listOf(more))) }
    }

    private fun ending(event: JsonObject) {
        val reason = JsonScalars.str(event["delta"] as? JsonObject, "stop_reason")
        finish = MessagesStop.entries.firstOrNull { it.wire == reason }?.chat ?: CHAT_STOP
        counts.read(event["usage"] as? JsonObject)
    }

    private fun stopped(): List<String> {
        ended = true
        val last = frame(mapOf("choices" to choice(JsonObject(emptyMap()), JsonPrimitive(finish ?: CHAT_STOP))))
        val counted = frame(mapOf("choices" to JsonArray(emptyList()), "usage" to counts.chat()))
        return listOfNotNull(last, counted.takeIf { usage }, COMPLETION_DONE)
    }

    private fun failed(event: JsonObject): List<String> {
        ended = true
        return listOf(errors.streamed(event))
    }

    /** One chunk that carries [delta] and finishes nothing. */
    private fun chunk(delta: JsonObject): String = frame(mapOf("choices" to choice(delta, JsonNull)))

    private fun choice(delta: JsonObject, finished: JsonElement): JsonArray = JsonArray(
        listOf(
            buildJsonObject {
                put(CHUNK_INDEX, 0)
                put("delta", delta)
                put("finish_reason", finished)
            },
        ),
    )

    private fun frame(fields: Map<String, JsonElement>): String = JsonWire.string(
        buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            fields.forEach { (name, value) -> put(name, value) }
        },
    )
}

/** What a Chat Completions stream says last, once its answer finished. */
internal const val COMPLETION_DONE: String = "[DONE]"

/** What every completion's id starts with, as OpenAI's own do. */
internal const val CHAT_ID_PREFIX: String = "chatcmpl-"

/** The `finish_reason` of an answer that ended because the model was done. */
internal const val CHAT_STOP: String = "stop"

/** The role of the one who answers, as Chat Completions names it. */
internal const val CHAT_ASSISTANT: String = "assistant"

// A block's place in a Messages answer, and a call's or a choice's in a Chat Completions one: both say `index`.
private const val CHUNK_INDEX = "index"
