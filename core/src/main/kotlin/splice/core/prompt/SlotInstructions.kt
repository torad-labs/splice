// NEW: V4-131, FEATURES.md 4.13 "Role instructions" — the standing text splice adds to the system
// prompt of every session bound to a team slot. The port belongs to :core so the turn feature reads
// it without depending on the sessions feature, which implements it.
package splice.core.prompt

/** The perf-row counter set to 1 on the turn whose slot text differs from the session's last turn. */
public const val SLOT_PROMPT_CHANGED: String = "slot_prompt_changed"

/** A session id to the address its peers SendMessage to, when the registry knows it. */
public fun interface SessionAddress {
    public operator fun invoke(session: String): String?
}

/** The slot text for one turn, and the label the turn's meta carries for where it came from. */
public data class SlotPrompt(val text: String, val source: String)

/** The slot text for a session's turn, and whether it changed since that session's last turn. */
public interface SlotInstructions {
    /** The text for [session]'s turn, or null when it is bound in no live (unarchived) team. */
    public fun forSession(session: String?): SlotPrompt?

    /** True when [prompt] differs from the text [session]'s previous turn carried. */
    public fun changed(session: String, prompt: SlotPrompt?): Boolean
}
