// What a loopback Responses backend streams: one flushed SSE frame, and the whole rounds that write a script for exec
// or answer in a word.
package splice.app.provider

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.OutputStream

/** Writes [json] as one frame, its lines joined, and flushes it so the head reads it now. */
internal fun OutputStream.responsesEvent(json: String) {
    write(("data: " + json.lineSequence().joinToString("") + "\n\n").toByteArray())
    flush()
}

/** The next part of the script the round writes for exec. */
internal fun OutputStream.execDelta(text: String) = responsesEvent(
    """{"type":"response.custom_tool_call_input.delta","output_index":0,"delta":${JsonPrimitive(text)}}""",
)

/** The events of one whole round. The caller names the ids, since what a head pairs depends on them. */
internal object ResponsesRounds {
    fun exec(itemId: String, callId: String, responseId: String, source: String): List<JsonObject> {
        fun call(input: String) = buildJsonObject {
            put("type", "custom_tool_call")
            put("id", itemId)
            put("call_id", callId)
            put("name", "exec")
            put("input", input)
        }
        return listOf(
            item("response.output_item.added", call("")),
            delta("response.custom_tool_call_input.delta", source),
            completed(responseId, JsonArray(listOf(call(source)))),
        )
    }

    fun answer(itemId: String, responseId: String): List<JsonObject> {
        val message = buildJsonObject {
            put("type", "message")
            put("id", itemId)
        }
        return listOf(
            item("response.output_item.added", message),
            delta("response.output_text.delta", "done"),
            item("response.output_item.done", message),
            completed(responseId, JsonArray(emptyList())),
        )
    }

    private fun item(type: String, item: JsonObject): JsonObject = buildJsonObject {
        put("type", type)
        put("output_index", 0)
        put("item", item)
    }

    private fun delta(type: String, text: String): JsonObject = buildJsonObject {
        put("type", type)
        put("output_index", 0)
        put("delta", text)
    }

    private fun completed(id: String, output: JsonArray): JsonObject = buildJsonObject {
        put("type", "response.completed")
        putJsonObject("response") {
            put("id", id)
            put("status", "completed")
            putJsonObject("usage") {
                put("input_tokens", 100)
                put("output_tokens", 7)
            }
            put("output", output)
        }
    }
}
