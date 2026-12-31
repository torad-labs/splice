// NEW: Dec 22, 2026 — the text Claude Code writes for the model in the person's own messages, told apart from what the
// person typed. Three readers each kept a part of this list, and one that missed a note took it for the person's words:
// it ended a GPT script that was still running, or began a turn in the middle of one.
package splice.core.client

/** Claude Code's tool that loads a skill. Its answer only names the skill: the instructions stand beside that answer as
 *  a text of their own, and nothing in it tells them from the person's words. */
public const val SKILL_TOOL: String = "Skill"

/** Desktop opens these MCP Apps from the tool call itself. A script returns just the acknowledgement.
 *  A drawing discovered through ToolSearch needs its own declaration alongside the scripts, too. */
public val desktopAppTools: Set<String> = setOf(
    "mcp__visual__show_widget",
    "mcp__visualize__show_widget",
    "mcp__visual__html_render",
    "mcp__tableapp__render_table",
    "mcp__templateapp__show_note",
)

public class ClientNotes {
    /** Only a complete Claude Code billing line is metadata. Keep any instructions after it. */
    public fun withoutAttribution(text: String): String = text.replaceFirst(ATTRIBUTION, "")


    /** [text] without the notes Claude Code marks with its own tags: what the person typed, or nothing. */
    public fun without(text: String): String = TAGGED.replace(text, "").trim()

    /** Whether [text], sent beside a tool's result, is Claude Code's alone. */
    public fun only(text: String): Boolean {
        val plain = without(text)
        return plain.isEmpty() || isBoundary(plain) || plain.startsWith(NON_USER) ||
            plain.startsWith("[Image:") && plain.lineSequence().all(IMAGE_NOTE::matches)
    }

    /** Whether [text] is the line Claude Code writes after a result that loaded a tool. It gives Claude a turn boundary
     *  there and tells the model nothing. */
    public fun isBoundary(text: String): Boolean = text.trim() == TOOL_LOADED

    /** Whether [text] is what Claude Code writes when a turn is stopped or a tool call refused. It may go on to say
     *  "for tool use". */
    public fun isInterruption(text: String): Boolean = text.startsWith("[Request interrupted by user")

    /** Whether [text], sent beside a [SKILL_TOOL] answer, is there because of the person: Claude Code opens what they
     *  typed while tools ran with a line of its own, and writes another where they stopped them. */
    public fun isFromPerson(text: String): Boolean = isInterruption(text) || text.startsWith(TYPED_MEANWHILE)
}

private const val TOOL_LOADED = "Tool loaded."
private const val NON_USER = "[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\n"

private val IMAGE_NOTE = Regex(
    """\[Image: original \d+x\d+, displayed at \d+x\d+\. """ +
        """Multiply coordinates by \d+\.\d+ to map to original image\.]""",
)

private const val TYPED_MEANWHILE = "The user sent a new message while you were working:"

/** System reminders, a background task's notification, and the caveat before a command. */
private val TAGGED =
    Regex("<(system-reminder|task-notification|local-command-caveat)>.*?</\\1>", RegexOption.DOT_MATCHES_ALL)

private val ATTRIBUTION = Regex(
    """^x-anthropic-billing-header: cc_version=[^;\s]+; cc_entrypoint=[^;\s]+;""" +
        """(?: [a-z_]+=[^;\s]+;)*[ \t]*(?:\r?\n|$)""",
)
