// Oversized tool-heavy histories should not require a model call for every page before seeing the question.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Keep every spoken turn inline. Only prior structured tool blocks are eligible for indexed retrieval.
 * Record numbers belong to the active message prefix, never the archived chat or a filesystem path. */
internal class DoorHistoryRecords(earlier: List<JsonObject>, tool: String) {
    private val entries = mutableListOf<List<String>>()
    val history: String?

    init {
        val turns = earlier.mapNotNull { DoorAgyRequestParser.formatMessage(it, this) }
        history = if (entries.isEmpty()) {
            null
        } else {
            "Prior tool records are available via $tool with record and page (starting at 1). " +
                "Read the records you need instead of repeating work.\n\n" + DoorOpeningHandoff().history(turns)
        }
    }

    fun reference(block: JsonObject, text: String): String? {
        if (text.length < MIN_RECORD_CHARS) return null
        val label = when (JsonScalars.str(block, ASK_TYPE)) {
            BLOCK_TOOL_USE -> "Tool " + JsonScalars.str(block, ASK_NAME).orEmpty()
            BLOCK_TOOL_RESULT -> if (JsonScalars.str(block, "is_error") == "true") "Tool error" else "Tool result"
            else -> return null
        }
        val pages = DoorPageSlices().split(text)
        entries.add(pages)
        return "[$label, record ${entries.size}, pages 1-${pages.size}]"
    }

    fun read(number: Int, page: Int): DoorToolAnswer {
        val entry = entries.getOrNull(number - 1)
            ?: return DoorToolAnswer("Choose a record in the current conversation.", true)
        val text = entry.getOrNull(page) ?: return DoorToolAnswer("Choose page 1 to ${entry.size}.", true)
        return DoorToolAnswer(text, false)
    }
}

// why: short calls and results cost roughly as much as their reference and are useful inline.
private const val MIN_RECORD_CHARS = 128
