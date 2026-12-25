// NEW: Oct 13, 2026. The one list of words each word-valued knob takes. A word outside its list is
// refused by name at every layer (ConfigCoercion), never mapped to a fallback, and GET /api/config sends
// the list so the console builds the control from it (gap 458). Before this, quotaPoll read
// any word but "off" as auto, and showReasoning read any unknown word as thinking, which is not even its
// default. The budget words lived as a private copy in ConfigCoercion and an internal one in
// :features-usage, which now reads these. effort and summary are splice's own words too (Oct 13):
// how each becomes a vendor's rung stays in the provider modules (DefaultEffortVocabulary, GrokEffortVocabulary,
// ResponsesEffort), which already map every word listed here.
package splice.core.config

/** The words a word-valued knob takes, in the order a person picks from. */
public object KnobWords {
    public const val BUDGET_WARN: String = "warn"
    public const val BUDGET_BLOCK: String = "block"

    /** The actions a budget may name: [BUDGET_WARN] or [BUDGET_BLOCK]. */
    public val BUDGET_ACTIONS: List<String> = listOf(BUDGET_WARN, BUDGET_BLOCK)

    /** Whether splice reads each head's plan limits. */
    public val QUOTA_POLL: List<String> = listOf("auto", "off")

    public const val WAKE_LIST: String = "list"
    public const val WAKE_ON: String = "on"
    public const val WAKE_OFF: String = "off"

    /** Sessions stopped by a plan limit whose end splice worked out itself: only written down, or woken. "off" leaves
     *  every stopped session alone. */
    public val SESSION_WAKE: List<String> = listOf(WAKE_LIST, WAKE_ON, WAKE_OFF)

    /** Where a model's reasoning shows: in the reply, in Claude Code's thinking block, or nowhere. */
    public val SHOW_REASONING: List<String> = listOf("text", "thinking", "off")

    /** How hard a model reasons by default, from none to max. Unset is the model's own. */
    public val EFFORT: List<String> = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    /** How much of a model's reasoning it summarises back. */
    public val SUMMARY: List<String> = listOf("detailed", "concise", "auto", "none")

    /** How long a Responses head's answers run: the three text.verbosity values the Responses API and Codex take.
     *  Unset is what the head sends with no setting. */
    public val VERBOSITY: List<String> = listOf("low", "medium", "high")

    /** The choices, or null for a setting without an enumerated vocabulary. */
    public fun of(knob: Knob): List<String>? = (knob.rule as? TextRule)?.words
}
