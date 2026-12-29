// Oversized histories should not require a model call for every page before seeing the question.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject

/** Keeps spoken turns inline whenever they fit within agy's prompt envelope, indexing prior structured tool/document
 * blocks first and collapsing oldest spoken turns into append-invariant records only when earlier history itself
 * exceeds the prompt budget. Record numbers belong to the active message prefix in forward order, so appending later
 * turns never renumbers earlier records. */
internal class DoorHistoryRecords(earlier: List<JsonObject>, private val tool: String) {
    private val entries = mutableListOf<List<String>>()
    private val turns = mutableListOf<RecordedTurn>()
    private var structuredRecords = 0
    val history: String?

    init {
        val handoff = DoorOpeningHandoff()
        for ((index, message) in earlier.withIndex()) {
            val formatted = DoorAgyRequestParser.formatMessage(message, this) ?: continue
            val role = if (formatted.startsWith("Assistant:")) "Assistant" else "User"
            val reserved = reserveSpokenTurn(role, formatted)
            turns += RecordedTurn(
                inlineText = formatted,
                referenceText = reserved ?: formatted,
                collapsible = reserved != null,
                isSummary = index == 0 && handoff.isSummaryMessage(message),
            )
        }
        history = render(turns.map { it.inlineText }, structuredRecords > 0)
    }

    fun reference(label: String, text: String): String? {
        if (text.length < MIN_RECORD_CHARS) return null
        val pages = DoorPageSlices().split(text)
        entries.add(pages)
        structuredRecords += 1
        return "[$label, record ${entries.size}, pages 1-${pages.size}]"
    }

    /** Renders history so [ask] fits within [size] on turn 1 when [ask.latestUserContent] itself fits. */
    fun historyFor(ask: DoorAgyAsk, size: DoorPromptSize): String? {
        if (history != null && fits(ask, history, size)) return history
        if (!fits(ask, null, size)) return history
        val collapsible = collapsibleIndices()
        if (collapsible.isEmpty()) return history
        return searchCollapsedFit(ask, size, collapsible) ?: history
    }

    fun read(number: Int, page: Int): DoorToolAnswer {
        val entry = entries.getOrNull(number - 1)
            ?: return DoorToolAnswer("Choose a record in the current conversation.", true)
        val text = entry.getOrNull(page) ?: return DoorToolAnswer("Choose page 1 to ${entry.size}.", true)
        return DoorToolAnswer(text, false)
    }

    private fun collapsibleIndices(): List<Int> {
        val ordinary = turns.indices.filter { turns[it].collapsible && !turns[it].isSummary }
        val summaries = turns.indices.filter { turns[it].collapsible && turns[it].isSummary }
        return ordinary + summaries
    }

    private fun searchCollapsedFit(ask: DoorAgyAsk, size: DoorPromptSize, collapsible: List<Int>): String? {
        var low = 1
        var high = collapsible.size
        var best: String? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = renderedWithCollapsed(collapsible.take(mid).toSet())
            if (candidate != null && fits(ask, candidate, size)) {
                best = candidate
                high = mid - 1
            } else {
                low = mid + 1
            }
        }
        return best
    }

    private fun renderedWithCollapsed(collapsed: Set<Int>): String? =
        render(
            turns.mapIndexed { idx, turn -> if (idx in collapsed) turn.referenceText else turn.inlineText },
            includeHeader = true,
        )

    private fun reserveSpokenTurn(role: String, formatted: String): String? {
        if (formatted.encodeToByteArray().size < MIN_SPOKEN_RECORD_BYTES) return null
        val pages = DoorPageSlices().split(formatted)
        entries.add(pages)
        return "[Earlier $role turn, record ${entries.size}, pages 1-${pages.size}]"
    }

    private fun render(renderedTurns: List<String>, includeHeader: Boolean): String? {
        if (!includeHeader) return null
        val conversation = DoorOpeningHandoff().history(renderedTurns) ?: return null
        return "Prior tool records are available via $tool with record and page (starting at 1). " +
            "Read the records you need instead of repeating work.\n\n" + conversation
    }

    private fun fits(ask: DoorAgyAsk, candidateHistory: String?, size: DoorPromptSize): Boolean {
        val candidate = ask.copy(transcript = ask.transcript.copy(history = candidateHistory))
        return size.overflow(candidate, fresh = true) == null
    }

    private data class RecordedTurn(
        val inlineText: String,
        val referenceText: String,
        val collapsible: Boolean,
        val isSummary: Boolean,
    )
}

// why: short calls and results cost roughly as much as their reference and are useful inline.
private const val MIN_RECORD_CHARS = 128

// why: spoken turns under 256 UTF-8 bytes stay inline and do not allocate a record slot ahead of tool records.
private const val MIN_SPOKEN_RECORD_BYTES = 256
