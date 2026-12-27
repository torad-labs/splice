// The opening prefix of a fresh Door `agy acp` session: the system prompt and the conversation so far. A client that
// compacted keeps a tail of recent messages after its summary, which can overflow agy's prompt again, and it does not
// compact twice for one message. Only then are the oldest of those kept messages left out.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.provider.antigravity.AgyPromptBudget

internal class DoorOpeningHandoff(private val budget: AgyPromptBudget = AgyPromptBudget()) {
    fun systemPrefix(systemPrompt: String?): String? =
        systemPrompt?.takeIf { it.isNotBlank() }?.let { SYSTEM_PREFIX + it }

    /** [earlier] is each message before [latest] as text, the first of them [opener]. */
    fun build(
        systemPrompt: String?,
        opener: JsonObject?,
        earlier: List<String>,
        latest: JsonElement?,
        compaction: Boolean,
    ): String? {
        val system = systemPrefix(systemPrompt)
        val whole = combine(system, earlier)
        val prompt = latest ?: JsonPrimitive("")
        val trims = !compaction && isCompactSummary(opener)
        if (!trims || fits(prompt, whole)) return whole
        return newestThatFit(system, earlier, prompt) ?: whole
    }

    /** The summary, the note and as many of the newest messages as fit; null when not even the first two do. */
    private fun newestThatFit(system: String?, earlier: List<String>, prompt: JsonElement): String? {
        var low = 1
        var high = earlier.size
        var best: String? = null
        while (low <= high) {
            val from = (low + high) ushr 1
            val kept = combine(system, listOf(earlier.first(), OMITTED_NOTE) + earlier.drop(from))
            if (fits(prompt, kept)) {
                best = kept
                high = from - 1
            } else {
                low = from + 1
            }
        }
        return best
    }

    fun history(earlier: List<String>): String? = combine(null, earlier)

    private fun combine(system: String?, history: List<String>): String? {
        val said = history.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = HISTORY_PREFIX)
        return listOfNotNull(system, said).takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    private fun fits(prompt: JsonElement, prefix: String?): Boolean =
        budget.measureTextBytes(prompt, prefix) <= budget.limitBytes

    /** The client may put its own context blocks before the summary in that message. */
    private fun isCompactSummary(message: JsonObject?): Boolean {
        val content = message?.get(ASK_CONTENT)
        val texts = (content as? JsonArray)?.map { JsonScalars.str(it as? JsonObject, ASK_TEXT) }
            ?: listOf(JsonScalars.str(content))
        return texts.any { text -> text.orEmpty().lineSequence().any { it.startsWith(COMPACT_SUMMARY_OPENING) } }
    }
}

private const val SYSTEM_PREFIX = "System instructions:\n"
private const val HISTORY_PREFIX = "Conversation so far:\n\n"
private const val COMPACT_SUMMARY_OPENING = "This session is being continued from a previous conversation"
private const val OMITTED_NOTE =
    "[Messages between the summary and the ones below were left out to fit the prompt limit]"
