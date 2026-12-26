// NEW: V4-390 — the one author of a lite turn's mid-conversation context message, and its recognizer.
package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars

/**
 * Claude Code sends a peer's message, a task notification and hook output as a role=system message.
 * codex never sends a `system` input item: its mid-conversation context is a developer message
 * (codex-rs core/src/context/hook_additional_context.rs:21), so a lite turn sends it that way
 * (2,579 system items in eight claudex sessions on Sep 28, 2,379 of them right after a tool output).
 * The explicit message type is what keeps it apart from the lite preamble's untyped developer items,
 * so code mode asks [isContext] instead of reading roles itself.
 */
public object ResponsesContextMessage {
    /** The role Claude Code gives these messages. */
    public const val CLIENT_ROLE: String = "system"

    public fun item(text: String): JsonObject = buildJsonObject {
        put("type", "message")
        put("role", "developer")
        put(CONTEXT_CONTENT, text)
    }

    public fun isContext(item: JsonObject?): Boolean =
        JsonScalars.str(item, "type") == "message" && JsonScalars.str(item, "role") == "developer"

    /**
     * [items] without each context message whose content an earlier context message in them already carried.
     *
     * Claude Code re-sends static reminders as system messages after every tool round, and each became its own
     * developer item: 52 identical copies of the output-style sentence in one gpt-6.3-astra request on Dec 15, 2026.
     * It also interleaves them (the style reminder, then a "user hasn't heard from you" nudge, every round), so a rule
     * that only dropped a repeat of the PREVIOUS message kept all 41 of an alternating pair in one gpt-6.1-terra
     * request the same day. The text reaches the model once, where it first appeared; every distinct message still
     * rides where the client put it. Whether an item goes depends only on the items before it, so a turn's input is
     * still the previous turn's plus a new tail and the cached prefix holds. That is also why a later copy cannot be
     * the one kept. Unchanged input comes back as the same instance.
     */
    public fun withoutRepeats(items: JsonArray): JsonArray {
        val seen = HashSet<JsonElement>()
        val styles = HashSet<String>()
        var changed = false
        val kept = items.mapNotNull { entry ->
            val message = entry as? JsonObject ?: return@mapNotNull entry
            if (!isContext(message)) return@mapNotNull entry
            val content = message[CONTEXT_CONTENT] ?: return@mapNotNull entry
            val next = if (seen.add(content)) {
                withoutRepeatedStyles(message, styles)?.takeIf {
                    it === message || seen.add(it.getValue(CONTEXT_CONTENT))
                }
            } else {
                null
            }
            if (next !== entry) changed = true
            next
        }
        return if (changed) JsonArray(kept) else items
    }

    // The client can bundle several style reminders with another notice in one text block. Only the style
    // paragraphs are independent: deduplicating arbitrary paragraphs would edit peer messages and hook output.
    private fun withoutRepeatedStyles(message: JsonObject, styles: MutableSet<String>): JsonObject? {
        val text = JsonScalars.str(message, CONTEXT_CONTENT) ?: return message
        if (STYLE_MARKER !in text) return message
        val kept = text.splitToSequence("\n\n").filter { paragraph ->
            !style.matches(paragraph) || styles.add(paragraph)
        }.joinToString("\n\n")
        return when {
            kept.isEmpty() -> null
            kept == text -> message
            else -> item(kept)
        }
    }

    private const val CONTEXT_CONTENT = "content"
    private const val STYLE_MARKER = " output style is active."
    private val style = Regex("""\S+${Regex.escape(STYLE_MARKER)}.*""")
}
