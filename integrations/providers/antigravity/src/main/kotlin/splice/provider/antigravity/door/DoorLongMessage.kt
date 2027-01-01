package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.provider.antigravity.PromptBlocks

/** Text which cannot travel in agy's wrapped user request stays in the prompt's authenticated
 * loopback bridge. No disk path, shell access, cross-chat handle or extra user turns. */
internal class DoorLongMessage(names: Set<String>) {
    private val name = generateSequence("splice_read_message") { it + "_" }.first { it !in names }
    private var pages = emptyList<String>()
    private var records: Lazy<DoorHistoryRecords>? = null
    private var next = 0
    private var images = emptyList<JsonElement>()
    var indexed = false
        private set
    var direct = false
        private set
    val tool = AnthropicToolDef(
        name,
        "Read message pages in order from 1. For an indexed tool call or result, give its record and page.",
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put(
                        "record",
                        buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                        },
                    )
                    put(
                        "page",
                        buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                        },
                    )
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("page")) })
        },
        local = true,
    )

    /** Rebuild references on demand after a native resume. A later request only appends to this same prefix. */
    fun bind(transcript: DoorAgyTranscript) {
        records = lazy { DoorHistoryRecords(transcript.earlier, name) }
    }

    fun clear() {
        indexed = false
        records = null
        pages = emptyList()
        direct = false
        images = emptyList()
        next = 0
    }

    fun prepare(ask: DoorAgyAsk, fresh: Boolean, canPage: Boolean = true): DoorAgyAsk {
        val chosen = if (fresh && canPage) indexHistory(ask.transcript) else ask.transcript
        val wire = ask.copy(transcript = chosen)
        if (indexed && DoorPromptSize().overflow(wire, fresh = true) == null) return wire
        // Even if the spoken turns alone need several pages, never put indexed results back into those pages.
        val content = ask.latestUserContent
        val prefix = if (fresh) chosen.openingPrefix else null
        val blocks = PromptBlocks(images = true).of(content, prefix)
        val text = blocks.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
        direct = !canPage
        images = (content as? JsonArray).orEmpty().filter { JsonScalars.str(it as? JsonObject, "type") == "image" }
        pages = DoorPageSlices().split(text, direct)
        next = 0
        val prompt = if (direct) nextPart() else pageRequest()
        val sent = ask.transcript.copy(systemOnlyPrefix = null, history = null)
        return ask.copy(latestUserContent = prompt, transcript = sent)
    }

    /** A follow-up uses the same paging budget as a tool-free turn. Preserve indexed history. */
    fun followUp(content: JsonArray): JsonElement {
        val blocks = PromptBlocks(images = true).of(content)
        val text = blocks.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
        if (text.length <= DIRECT_CHARS) return content
        images = content.filter { JsonScalars.str(it as? JsonObject, "type") == "image" }
        direct = true
        next = 0
        pages = DoorPageSlices().split(text, direct = true)
        return nextPart()
    }

    fun followUp(text: String): JsonElement {
        direct = true
        images = emptyList()
        next = 0
        pages = if (text.length > DIRECT_CHARS) DoorPageSlices().split(text, direct = true) else emptyList()
        return if (unread()) nextPart() else JsonPrimitive(text)
    }

    fun indexHistory(transcript: DoorAgyTranscript): DoorAgyTranscript {
        val current = transcript.history ?: return transcript
        val history = records?.value?.history ?: return transcript
        if (history.length >= current.length) return transcript
        indexed = true
        return transcript.copy(history = history)
    }

    private fun pageRequest() = buildJsonArray {
        add(
            buildJsonObject {
                put("type", "text")
                put(
                    "text",
                    "Read all ${pages.size} pages with $name in order before acting. " +
                        "They contain the conversation and the user's complete message, in their original order.",
                )
            },
        )
        images.forEach { add(it) }
    }

    /** A legacy server without HTTP MCP receives ordered ACP text parts on this same session.
     * No tool or intermediate answer is forwarded until the final part. */
    fun nextPart(): JsonArray = buildJsonArray {
        val body = pages[next++]
        val instruction = if (unread()) {
            "Acknowledge only. Do not act or call tools until the final part."
        } else {
            "This is the final part. Answer the complete request from all parts in order."
        }
        add(DoorToolRpc.text("Part $next of ${pages.size}. $instruction\n$body"))
        if (!unread()) images.forEach { add(it) }
    }

    fun answer(call: BridgedToolCall): DoorToolAnswer? {
        if (call.name != name) return null
        val index = (JsonScalars.int(call.input, "page") ?: 0) - 1
        if ("record" in call.input) {
            val number = JsonScalars.int(call.input, "record") ?: 0
            return records?.value?.read(number, index) ?: DoorToolAnswer("No history record for this message.", true)
        }
        if (index !in pages.indices || index > next) {
            return DoorToolAnswer("Read page ${next + 1} of ${pages.size}.", true)
        }
        next = maxOf(next, index + 1)
        return DoorToolAnswer(pages[index], false)
    }

    fun unread(): Boolean = next < pages.size
}

internal class DoorPageSlices {
    fun split(text: String, direct: Boolean = false): List<String> =
        if (direct) splitChars(text, DIRECT_CHARS) else splitUtf8(text, PAGE_UTF8_BYTES)

    private fun splitChars(text: String, limit: Int): List<String> = buildList {
        var from = 0
        while (from < text.length) {
            var end = minOf(from + limit, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            add(text.substring(from, end))
            from = end
        }
    }

    fun splitUtf8(text: String, maxBytes: Int): List<String> = buildList {
        var start = 0
        var index = 0
        var used = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            val width = Character.charCount(codePoint)
            val bytes = utf8Bytes(codePoint)
            if (used > 0 && used + bytes > maxBytes) {
                add(text.substring(start, index))
                start = index
                used = 0
            }
            index += width
            used += bytes
        }
        if (start < text.length) add(text.substring(start))
    }

    private fun utf8Bytes(codePoint: Int): Int = when {
        codePoint <= DOOR_UTF8_ONE_BYTE_MAX -> 1
        codePoint <= DOOR_UTF8_TWO_BYTE_MAX -> 2
        codePoint <= DOOR_UTF8_THREE_BYTE_MAX -> DOOR_UTF8_THREE_BYTES
        else -> DOOR_UTF8_FOUR_BYTES
    }
}

// why: keeps each MCP page within 32 KiB UTF-8 (well under agy's ~49 KB clip) while cutting round trips 4x.
private const val PAGE_UTF8_BYTES = 32_768

// why: even three-byte UTF-8 text fits with room for agy's wrapper and the part header.
private const val DIRECT_CHARS = 50_000
private const val DOOR_UTF8_ONE_BYTE_MAX = 0x7F
private const val DOOR_UTF8_TWO_BYTE_MAX = 0x7FF
private const val DOOR_UTF8_THREE_BYTE_MAX = 0xFFFF
private const val DOOR_UTF8_THREE_BYTES = 3
private const val DOOR_UTF8_FOUR_BYTES = 4
