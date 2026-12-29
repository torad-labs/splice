// NEW (2026-10-25): a streamed compaction's recording, collected into the ONE Messages body
// a non-stream retry reads. When Claude Code's streamed compaction dies it falls back to stream:false with
// the same request, and every dialect sends the same upstream bytes either way, so the fallback IS that
// compaction: it follows the detached drive's recording instead of starting a second read beside it
// (a 65 ms later fallback prefilled 646k again and starved the first).
// The frames are this head's own (SseFrameWriter's `event: X\ndata: {json}\n\n`), so the fold reads a
// closed shape: the message from its start, each block from its start and deltas, and the stop fields and
// usage from the message delta. Nothing is derived here; every value is copied off a frame (L3).
package splice.head.compact

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.head.wire.MESSAGE_DELTA

private const val DATA_LINE = "data:"
private const val PARTIAL_JSON = "partial_json"
private const val CITATION = "citation"
private const val CITATIONS = "citations"

internal class RecordedAnswer {
    private var start: JsonObject? = null
    private val blocks = ArrayList<RecordedBlock>()
    private val stop = LinkedHashMap<String, JsonElement>()
    private val usage = LinkedHashMap<String, JsonElement>()

    /** One recorded frame. Only its data line carries the event; the event line and a keepalive are skipped. */
    fun accept(frame: String) {
        frame.lineSequence()
            .filter { it.startsWith(DATA_LINE) }
            .mapNotNull { JsonScalars.objectOrNull(Json, it.removePrefix(DATA_LINE).trim()) }
            .forEach(::event)
    }

    /** The collected message, or null when the recording never started one. */
    fun message(): JsonObject? {
        val message = start ?: return null
        val content = JsonArray(blocks.map(RecordedBlock::json))
        return JsonObject(message + stop + mapOf("content" to content, "usage" to JsonObject(usage)))
    }

    private fun event(event: JsonObject) {
        when (JsonScalars.str(event, "type")) {
            "message_start" -> started(event["message"] as? JsonObject)
            "content_block_start" -> opened(event)
            "content_block_delta" -> delta(event)
            MESSAGE_DELTA -> ended(event)
            // ping, content_block_stop and the message's stop carry nothing a collected body keeps.
            else -> Unit
        }
    }

    private fun started(message: JsonObject?) {
        start = message ?: return
        (message["usage"] as? JsonObject)?.let(usage::putAll)
    }

    private fun opened(event: JsonObject) {
        val index = JsonScalars.int(event, "index") ?: return
        val block = event["content_block"] as? JsonObject ?: return
        while (blocks.size <= index) blocks.add(RecordedBlock(emptyMap()))
        blocks[index] = RecordedBlock(block)
    }

    private fun delta(event: JsonObject) {
        val index = JsonScalars.int(event, "index") ?: return
        val block = blocks.getOrNull(index) ?: return
        val delta = event["delta"] as? JsonObject ?: return
        delta.forEach { (field, value) -> if (field != "type") block.extend(field, value) }
    }

    private fun ended(event: JsonObject) {
        (event["delta"] as? JsonObject)?.forEach { (field, value) -> if (field != "type") stop[field] = value }
        (event["usage"] as? JsonObject)?.let(usage::putAll)
    }
}

/** One content block, from the fields it [opened] with and its deltas. Each delta field extends the block field of the
 *  same name (text, thinking, signature); a tool's input arrives as partial JSON, parsed whole at the end, and a citation
 *  joins the block's list. */
private class RecordedBlock(opened: Map<String, JsonElement>) {
    private val fields = LinkedHashMap(opened)

    /** The text fields that deltas extend, each written to in place: a summary may arrive in thousands of pieces. */
    private val written = HashMap<String, StringBuilder>()
    private val toolInput = StringBuilder()

    fun extend(field: String, value: JsonElement) {
        when {
            field == PARTIAL_JSON -> toolInput.append(JsonScalars.strOrEmpty(value))
            field == CITATION -> fields[CITATIONS] = JsonArray((fields[CITATIONS] as? JsonArray).orEmpty() + value)
            value is JsonPrimitive && value.isString -> textOf(field).append(JsonScalars.strOrEmpty(value))
            else -> {
                written.remove(field)
                fields[field] = value
            }
        }
    }

    /** What [field] holds so far. The field takes its place among the others now, and its whole text in [json]. */
    private fun textOf(field: String): StringBuilder = written.getOrPut(field) {
        val opened = JsonScalars.strOrEmpty(fields[field])
        fields[field] = JsonPrimitive(opened)
        StringBuilder(opened)
    }

    fun json(): JsonObject {
        val whole = LinkedHashMap(fields)
        written.forEach { (field, text) -> whole[field] = JsonPrimitive(text.toString()) }
        if (toolInput.isNotEmpty()) JsonScalars.objectOrNull(Json, toolInput.toString())?.let { whole["input"] = it }
        return JsonObject(whole)
    }
}
