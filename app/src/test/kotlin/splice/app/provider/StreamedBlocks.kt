// Folds a response's stream events back into the content blocks a client replays in its next request.
package splice.app.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class StreamedBlocks {
    private val blocks = sortedMapOf<Int, MutableMap<String, JsonElement>>()
    private val inputs = mutableMapOf<Int, StringBuilder>()

    fun take(event: JsonObject) {
        val index = event["index"]?.jsonPrimitive?.int ?: return
        when (event["type"]?.jsonPrimitive?.content) {
            "content_block_start" -> blocks[index] = event.getValue("content_block").jsonObject.toMutableMap()
            "content_block_delta" -> delta(index, event.getValue("delta").jsonObject)
        }
    }

    private fun delta(index: Int, delta: JsonObject) {
        val block = blocks.getValue(index)
        when (delta["type"]?.jsonPrimitive?.content) {
            "text_delta" -> append(block, "text", delta)
            "thinking_delta" -> append(block, "thinking", delta)
            "signature_delta" -> block["signature"] = delta.getValue("signature")
            "input_json_delta" -> inputs.getOrPut(index) { StringBuilder() }
                .append(delta.getValue("partial_json").jsonPrimitive.content)
        }
    }

    private fun append(block: MutableMap<String, JsonElement>, key: String, delta: JsonObject) {
        block[key] = JsonPrimitive(
            block[key]?.jsonPrimitive?.content.orEmpty() + delta.getValue(key).jsonPrimitive.content,
        )
    }

    fun blocks(): List<JsonObject> = blocks.map { (index, block) ->
        inputs[index]?.let { block["input"] = Json.parseToJsonElement(it.toString().ifEmpty { "{}" }) }
        JsonObject(block)
    }
}
