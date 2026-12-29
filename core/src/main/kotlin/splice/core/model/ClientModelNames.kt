// NEW: 2026-11-20 — the model ids Claude's own clients keep, and the readable name splice gives a selector they would
// drop. Claude Desktop (5.11492) and the Claude Code it starts in gateway mode (2.1.325, `ODe`/`Vo` and `sP`/`op`) keep
// a model id only when it names Claude (claude, anthropic or a tier) and no other lab; any id with gpt, grok, kimi,
// codex, deepseek, glm and the like in it is dropped before any other field is read, and a session or subagent on it
// falls back to the default model, saying nothing. `claude-grok--grok-4.7` is such an id. Mirror the client, never
// improve on it: the list below is the client's, word for word.
package splice.core.model

/** Whether Claude's clients keep a model id, and the readable name a selector they would drop is given instead. */
public object ClientModelNames {
    /** Claude Desktop's and Claude Code's own list of other labs' names, matched anywhere in a lowercased id. */
    private val otherLab = Regex(
        "ark-code|astron|command-r|deepseek|doubao|gemini|gemma|glm|gpt|grok|hermes|hy3|kimi|lfm|\\bling\\b|llama|" +
            "longcat|mimo|minimax|mistral|mixtral|moonshot|nemotron|openai|phi-|qianfan|qwen|tc-code|\\bunic\\b|yi-|" +
            "stepfun|step-3|seed-|bytedance|hunyuan|granite|amazon\\.nova|nova-|devstral|ministral|ernie|codex|arcee|" +
            "trinity|abab|phi\\d|\\bk2\\.|\\bm2\\.|jamba|arctic|solar|mercury|zamba|kat-coder|\\bds-|dpsk",
    )

    /** The same names in any case, for the text of an id as it is written: a lowercased copy can be longer. */
    private val labAsWritten = Regex(otherLab.pattern, RegexOption.IGNORE_CASE)
    private val claudeWords = listOf("claude", "sonnet", "opus", "haiku", "fable", "mythos", "anthropic")

    /** How a lab's name reads in a readable name; a name not here has a `_` after its first letter. */
    private val neutral = mapOf(
        "gpt" to "oai", "openai" to "oai", "codex" to "oai",
        "grok" to "xai",
        "kimi" to "moon", "moonshot" to "moon",
        "deepseek" to "dseek", "dpsk" to "dseek",
        "glm" to "zai",
        "gemini" to "gem", "gemma" to "gem",
        "qwen" to "qw", "llama" to "lla", "minimax" to "mmx", "nemotron" to "nemo",
        "mistral" to "mist", "mixtral" to "mixt", "devstral" to "devst", "ministral" to "minist",
    )

    /** True when Claude Desktop and its Claude Code keep [id] as a model id. */
    public fun kept(id: String): Boolean {
        val lower = id.lowercase()
        return !otherLab.containsMatchIn(lower) && claudeWords.any { it in lower }
    }

    /** The prefix a head's readable names start with: its selectors' [prefix] with each lab's name put another way. */
    public fun prefixOf(prefix: String): String = neutralized(prefix)

    /** [selector], of the head whose selectors start [prefix], as Claude's clients keep it: itself when they do, else
     *  [prefixOf] [prefix] and the model with each lab's name put another way. With [short], a model that starts with
     *  its lab's name (`grok-4.7` on `claude-grok--`) leaves it out when the prefix already says that lab:
     *  `claude-xai--4.7`. Another lab's model keeps its name (`gpt-4` there is `claude-xai--oai-4`), or two models
     *  would share one. A prefix that is the lab's other name already (`claude-xai--`, a provider keyed `xai`) says it
     *  too: until Nov 21, 2026 only a prefix that had to be put another way counted, so that provider's models
     *  read `claude-xai--xai-4.7` at the door while its head's read `claude-xai--4.7`. */
    public fun readable(selector: String, prefix: String, short: Boolean = true): String =
        named(selector, prefix, leadingLab(selector.removePrefix(prefix))?.takeIf { short && says(prefix, it) })

    /** The name [readable] gave until Dec 29, 2026, when a prefix put another way left out any lab's name. A saved
     *  publication lists only the names that differ from this one, so it is read by it and no client loses a name. */
    internal fun readableInPublication(selector: String, prefix: String): String {
        val lead = leadingLab(selector.removePrefix(prefix))
        return named(selector, prefix, lead?.takeIf { prefixOf(prefix) != prefix || says(prefix, it) })
    }

    /** [readable], the model without [lead], the lab's name it starts with, where there is one to leave out. */
    private fun named(selector: String, prefix: String, lead: String?): String {
        if (kept(selector)) return selector
        val model = selector.removePrefix(prefix)
        return prefixOf(prefix) + neutralized(lead?.let { model.substring(it.length + 1) } ?: model)
    }

    /** Whether the readable form of [prefix] carries [lab] under its other name. */
    private fun says(prefix: String, lab: String): Boolean = otherName(lab).lowercase() in prefixOf(prefix).lowercase()

    /** The lab's name [model] starts with, as written there and followed by `-`; null when it starts with none. */
    private fun leadingLab(model: String): String? =
        labAsWritten.find(model)?.value?.takeIf { model.startsWith("$it-") }

    private fun neutralized(text: String): String = labAsWritten.replace(text) { otherName(it.value) }

    private fun otherName(lab: String): String = neutral[lab.lowercase()] ?: (lab.take(1) + "_" + lab.drop(1))
}
