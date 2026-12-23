// NEW: Dec 22, 2026 — the text Claude Code writes for the model in the person's own messages, told apart from what the
// person typed. Three readers each kept a part of this list, and one that missed a note took it for the person's words:
// it ended a GPT script that was still running, or began a turn in the middle of one.
package splice.core.client

public class ClientNotes {
    /** [text] without the notes Claude Code marks with its own tags: what the person typed, or nothing. */
    public fun without(text: String): String = TAGGED.replace(text, "").trim()

    /** Whether [text], sent beside a tool's result, is Claude Code's alone. */
    public fun only(text: String): Boolean = isBoundary(text) || without(text).isEmpty()

    /** Whether [text] is the line Claude Code writes after a result that loaded a tool. It gives Claude a turn boundary
     *  there and tells the model nothing. */
    public fun isBoundary(text: String): Boolean = text.trim() == TOOL_LOADED
}

private const val TOOL_LOADED = "Tool loaded."

/** System reminders, a background task's notification, and the caveat before a command. */
private val TAGGED =
    Regex("<(system-reminder|task-notification|local-command-caveat)>.*?</\\1>", RegexOption.DOT_MATCHES_ALL)
