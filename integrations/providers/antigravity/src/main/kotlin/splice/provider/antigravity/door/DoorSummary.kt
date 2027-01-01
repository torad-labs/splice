package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

private const val DOOR_SUMMARY_START = "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n"
private const val DOOR_SUMMARY_END = " a <summary> block. " +
    "Tool calls will be rejected and you will fail the task."
private const val DOOR_MENU_OPEN = "\n<available_skills>\n"
private const val DOOR_MENU_CLOSE = "\n</available_skills>"

/** Only the explicit Desktop summarizer can finish an idle conversation. The ordinary
 * compaction classifier also recognizes quotes, other templates and system instructions. */
internal class DoorSummary {
    fun matches(turn: DoorTurnScope, ask: DoorAgyAsk): Boolean {
        if (!turn.compaction || !turn.desktopInput) return false
        if (turn.auxiliary || turn.sessionHint.isNullOrBlank()) return false
        val text = JsonScalars.str(ask.latestUserContent) ?: return false
        return text.startsWith(DOOR_SUMMARY_START) && text.endsWith(DOOR_SUMMARY_END)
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
internal class SummaryOwner(ask: DoorAgyAsk) {
    private val client = ask.clientSession
    private val model = ask.model
    private val effort = ask.effort
    private val tools = ask.tools

    fun matches(session: String?, ask: DoorAgyAsk): Boolean =
        client != null && client == session && model == ask.model && effort == ask.effort && tools == ask.tools
}
