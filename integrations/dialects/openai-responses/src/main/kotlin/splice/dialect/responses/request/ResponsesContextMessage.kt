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
        put(CONTENT, text)
    }

    public fun isContext(item: JsonObject?): Boolean =
        JsonScalars.str(item, "type") == "message" && JsonScalars.str(item, "role") == "developer"

    /**
     * [items] without each context message whose content repeats the context message before it.
     *
     * Claude Code re-sends a static reminder (an output style's, for one) as a system message after every tool round,
     * and each became its own developer item: 52 identical copies of one sentence in a single gpt-6.3-astra request on
     * Dec 15, 2026. Only an exact repeat of the PREVIOUS context message goes, so a distinct reminder, and the same one
     * after a different one, still ride where the client put them. Whether an item goes depends only on the items
     * before it, so a turn's input is still the previous turn's plus a new tail and the cached prefix holds.
     * Unchanged input comes back as the same instance.
     */
    public fun withoutRepeats(items: JsonArray): JsonArray {
        var previous: JsonElement? = null
        var dropped = false
        val kept = items.filter { item ->
            val message = item as? JsonObject
            if (message == null || !isContext(message)) return@filter true
            val content = message[CONTENT]
            val repeat = content == previous
            previous = content
            if (repeat) dropped = true
            !repeat
        }
        return if (dropped) JsonArray(kept) else items
    }
}

private const val CONTENT = "content"
