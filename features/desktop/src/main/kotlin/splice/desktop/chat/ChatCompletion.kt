// NEW: any-harness. A turn's whole answer, errors and token counts as a Chat Completions client reads them: the
// parts of the answering half that are not a stream (ChatChunks is the stream).
package splice.desktop.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.http.RefusalShape
import splice.http.RefusalVoice

/** The token counts of one answer, kept as its events report them and said as Chat Completions counts them.
 *  Messages counts what it read from a cache apart from `input_tokens`; `prompt_tokens` is all a request sent. */
internal class CompletionUsage {
    private var input = 0L
    private var cacheRead = 0L
    private var cacheWritten = 0L
    private var output = 0L

    /** Takes each count [usage] names; one it leaves out keeps what an earlier event said. */
    fun read(usage: JsonObject?) {
        JsonScalars.long(usage, "input_tokens")?.let { input = it }
        JsonScalars.long(usage, "cache_read_input_tokens")?.let { cacheRead = it }
        JsonScalars.long(usage, "cache_creation_input_tokens")?.let { cacheWritten = it }
        JsonScalars.long(usage, "output_tokens")?.let { output = it }
    }

    fun chat(): JsonObject {
        val prompt = input + cacheRead + cacheWritten
        return buildJsonObject {
            put("prompt_tokens", prompt)
            put("completion_tokens", output)
            put("total_tokens", prompt + output)
            put("prompt_tokens_details", buildJsonObject { put("cached_tokens", cacheRead) })
        }
    }
}

/** An error of the gateway's, which it writes in Anthropic's shape, in OpenAI's. */
internal class ChatErrors {
    private val voice = RefusalVoice("", RefusalShape.OPENAI)

    /** [answer], the body the gateway refused a request with under [status], in OpenAI's shape; null when it is no
     *  error of the gateway's. */
    fun refused(status: Int, answer: JsonObject): String? {
        if (JsonScalars.str(answer, "type") != MessagesEvent.ERROR.wire) return null
        return voice.body(status, message(answer))
    }

    /** [event], an error that ended a stream already open, as the one event's data OpenAI's SDKs raise an error
     *  from. A stream has no status of its own, so the error's type says which it would have been. */
    fun streamed(event: JsonObject): String {
        val status = when (JsonScalars.str(event["error"] as? JsonObject, "type")) {
            "invalid_request_error" -> HttpStatus.BAD_REQUEST
            "authentication_error" -> HttpStatus.UNAUTHORIZED
            "permission_error" -> HttpStatus.FORBIDDEN
            "not_found_error" -> HttpStatus.NOT_FOUND
            "request_too_large" -> HttpStatus.CONTENT_TOO_LARGE
            "rate_limit_error" -> HttpStatus.TOO_MANY_REQUESTS
            "overloaded_error" -> HttpStatus.OVERLOADED
            else -> HttpStatus.INTERNAL_SERVER_ERROR
        }
        return voice.body(status, message(event))
    }

    private fun message(answer: JsonObject): String =
        JsonScalars.str(answer["error"] as? JsonObject, "message") ?: "the gateway answered an error with no message"
}

/** A whole answer, which the gateway writes as one Messages message, as one `chat.completion`. */
internal class ChatCompletion(private val model: String, private val created: Long) {
    /** [message] as a completion; null when it is no message of the gateway's. */
    fun of(message: JsonObject): String? {
        if (JsonScalars.str(message, "type") != "message") return null
        val blocks = (message["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val text = blocks.filter { JsonScalars.str(it, "type") == "text" }
            .joinToString("") { JsonScalars.str(it, "text").orEmpty() }
        val thought = blocks.filter { JsonScalars.str(it, "type") == "thinking" }
            .joinToString("") { JsonScalars.str(it, "thinking").orEmpty() }
        val calls = blocks.filter { JsonScalars.str(it, "type") == "tool_use" }.map(::call)
        val reason = JsonScalars.str(message, "stop_reason")
        val counts = CompletionUsage().also { it.read(message["usage"] as? JsonObject) }
        val said = buildJsonObject {
            put("role", CHAT_ASSISTANT)
            if (text.isEmpty() && calls.isNotEmpty()) put("content", JsonNull) else put("content", text)
            if (thought.isNotEmpty()) put("reasoning_content", thought)
            if (calls.isNotEmpty()) put("tool_calls", JsonArray(calls))
        }
        val choice = buildJsonObject {
            put("index", 0)
            put("message", said)
            put("finish_reason", MessagesStop.entries.firstOrNull { it.wire == reason }?.chat ?: CHAT_STOP)
        }
        val completion = buildJsonObject {
            put("id", CHAT_ID_PREFIX + JsonScalars.str(message, "id").orEmpty())
            put("object", "chat.completion")
            put("created", created)
            put("model", model)
            put("choices", JsonArray(listOf(choice)))
            put("usage", counts.chat())
        }
        return JsonWire.string(completion)
    }

    private fun call(block: JsonObject): JsonObject = buildJsonObject {
        put("id", JsonScalars.str(block, "id").orEmpty())
        put("type", "function")
        put(
            "function",
            buildJsonObject {
                put("name", JsonScalars.str(block, "name").orEmpty())
                put("arguments", JsonWire.string(block["input"] as? JsonObject ?: JsonObject(emptyMap())))
            },
        )
    }
}
