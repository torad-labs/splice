package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.client.COMPACT_SUMMARY_OPENING
import splice.core.util.JsonScalars

private const val DOOR_SUMMARY_START = "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n"
private const val DOOR_SUMMARY_END = " a <summary> block. " +
    "Tool calls will be rejected and you will fail the task."
private const val DOOR_MENU_OPEN = "\n<available_skills>\n"
private const val DOOR_MENU_CLOSE = "\n</available_skills>"

/** Only the explicit Desktop summarizer can finish an idle conversation. The ordinary
 * compaction classifier also recognizes quotes, other templates and system instructions. */
internal class DoorSummary {
    fun matches(turn: DoorTurnScope, conversation: DoorConversation): Boolean {
        if (!turn.compaction || !turn.desktopInput) return false
        if (turn.auxiliary || turn.sessionHint.isNullOrBlank()) return false
        return matchesInput(conversation)
    }

    /** A summary is speculative until Desktop places its body at the active boundary.
     * Bind only its digest, never archive the text or search tool results for a quote. */
    fun generated(answer: String): String? {
        // Desktop retains inline tag examples. Only the outer pair delimits the report.
        val text = answer.trimStart()
        val report = if (text.startsWith("<analysis>")) text.substringAfter("</analysis>", "") else text
        val body = report.substringAfter("<summary>", "").substringBeforeLast("</summary>", "")
        return digest(body)
    }

    fun adopted(first: JsonObject?): String? {
        if (JsonScalars.str(first, ASK_ROLE) != ASK_USER) return null
        val content = first?.get(ASK_CONTENT)
        val opening = if (content is JsonArray) {
            text(content.firstOrNull() as? JsonObject)
        } else {
            JsonScalars.strIfString(content)
        }
        if (!opening.startsWith(COMPACT_SUMMARY_OPENING)) return null
        val body = opening.substringAfter("\nSummary:\n", "")
            .substringBeforeLast("\n\nIf you need specific details from before compaction")
        return digest(body)
    }

    private fun digest(body: String): String? =
        body.trim().takeIf { it.isNotEmpty() }?.let { DoorDigests().of(listOf(it)) }

    private fun matchesInput(conversation: DoorConversation): Boolean {
        val input = conversation.input
        val blocks = input as? JsonArray ?: return instruction(JsonScalars.strIfString(input))
        if (!instruction(text(blocks.lastOrNull() as? JsonObject))) return false
        val prefix = blocks.dropLast(1)
        return when {
            prefix.isEmpty() -> true
            else -> notice(prefix) || results(prefix, conversation)
        }
    }

    private fun instruction(text: String): Boolean =
        text.startsWith(DOOR_SUMMARY_START) && text.endsWith(DOOR_SUMMARY_END)

    private fun text(block: JsonObject?): String =
        if (JsonScalars.str(block, ASK_TYPE) == ASK_TEXT) JsonScalars.str(block, ASK_TEXT).orEmpty() else ""

    // Desktop adds one LF when joining a pending completion notice to its own summary request.
    private fun notice(prefix: List<JsonElement>): Boolean {
        val first = text(prefix.singleOrNull() as? JsonObject)
        return first.endsWith('\n') && ThreadNotice().targets(first.dropLast(1)).isNotEmpty()
    }

    /** Match structured responses only against the immediately preceding assistant call(s).
     * A quoted tool result, human correction or arbitrary text must keep its normal tools. */
    private fun results(prefix: List<JsonElement>, conversation: DoorConversation): Boolean {
        val previous = conversation.dialogue.dropLast(1).lastOrNull() ?: return false
        if (JsonScalars.str(previous, ASK_ROLE) != ASK_ASSISTANT) return false
        val ids = (previous[ASK_CONTENT] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { JsonScalars.str(it, ASK_TYPE) == "tool_use" && JsonScalars.str(it, "name") == READ_TRANSCRIPT }
            .mapNotNull { JsonScalars.str(it, "id") }.toSet()
        return prefix.all {
            val item = it as? JsonObject
            JsonScalars.str(item, ASK_TYPE) == "tool_result" && JsonScalars.str(item, "tool_use_id") in ids
        }
    }

    /** A cold summarizer cannot execute skills. Keep every instruction around the generated
     * menu. Require the whole menu inside one Desktop block, never across user/project text. */
    fun cold(request: JsonObject, ask: DoorAgyAsk): DoorAgyAsk {
        val transcript = ask.transcript
        val prefix = transcript.systemOnlyPrefix ?: return ask
        val blocks = request["system"] as? JsonArray ?: return ask
        val block = blocks.mapNotNull { JsonScalars.str(it as? JsonObject, ASK_TEXT)?.trim() }
            .singleOrNull { it.startsWith("<skills>") && DOOR_MENU_OPEN in it } ?: return ask
        val reduced = withoutMenu(block) ?: return ask
        return ask.copy(transcript = transcript.copy(systemOnlyPrefix = prefix.replaceFirst(block, reduced)))
    }

    private fun withoutMenu(block: String): String? {
        val start = block.indexOf(DOOR_MENU_OPEN)
        val end = block.indexOf(DOOR_MENU_CLOSE)
        if (end < start + DOOR_MENU_OPEN.length) return null
        if (block.lastIndexOf(DOOR_MENU_OPEN) != start || block.lastIndexOf(DOOR_MENU_CLOSE) != end) return null
        if (!block.substring(0, start).endsWith("</skills_instructions>\n")) return null
        val entries = block.substring(start + DOOR_MENU_OPEN.length, end)
        if (!entries.startsWith("<skill>\n") || !entries.endsWith("\n</skill>")) return null
        return block.removeRange(start, end + DOOR_MENU_CLOSE.length)
    }
}

/** Receipt for the last successful final answer only. No pending tool, cancellation,
 * changed capability or other Desktop session can donate its conversation. */
internal data class SummaryOwner(
    val client: String,
    val model: String,
    val effort: String?,
    val tools: List<AnthropicToolDef>,
)

internal fun interface SummaryReceipt {
    operator fun invoke(answer: String)
}
