package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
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
    private var next = 0
    val tool = AnthropicToolDef(
        name,
        "Read a numbered page of the current oversized user message. Start at 1 and read in order.",
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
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

    fun clear() {
        pages = emptyList()
        next = 0
    }

    fun prepare(ask: DoorAgyAsk, fresh: Boolean): DoorAgyAsk {
        val content = ask.latestUserContent ?: JsonPrimitive("")
        val prefix = if (fresh) ask.transcript.openingPrefix else null
        val blocks = PromptBlocks(images = true).of(content, prefix)
        val text = blocks.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
        pages = split(text)
        next = 0
        val prompt = buildJsonArray {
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
            (content as? JsonArray).orEmpty().filter { JsonScalars.str(it as? JsonObject, "type") == "image" }
                .forEach { add(it) }
        }
        return ask.copy(latestUserContent = prompt, transcript = ask.transcript.copy(openingPrefix = null))
    }

    fun answer(call: BridgedToolCall): DoorToolAnswer? {
        if (call.name != name) return null
        val index = (JsonScalars.int(call.input, "page") ?: 0) - 1
        if (index !in pages.indices || index > next) {
            return DoorToolAnswer("Read page ${next + 1} of ${pages.size}.", true)
        }
        next = maxOf(next, index + 1)
        return DoorToolAnswer(pages[index], false)
    }

    fun unread(): Boolean = next < pages.size

    private fun split(text: String): List<String> = buildList {
        var from = 0
        while (from < text.length) {
            var end = minOf(from + PAGE_CHARS, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            add(text.substring(from, end))
            from = end
        }
    }
}

// why: a page fits within 24 KiB even for three-byte UTF-8 characters.
private const val PAGE_CHARS = 8_192
