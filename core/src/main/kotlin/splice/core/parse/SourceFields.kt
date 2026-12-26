// NEW: which top-level fields of a source request splice has read. Claude Code updates itself, and on 2026-11-09 a
// request carrying its `diagnostics` field, which splice did not list, refused every claudex turn for 67 minutes. A
// field splice has never heard of is left out of the turn and named to the person instead, unless they turned that off
// (knob `leaveOutUnknownFields`). A field listed here that a dialect cannot carry is still that dialect's to refuse.
package splice.core.parse

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** The top-level fields of a source Messages request, told apart by whether splice knows them. */
public class SourceFields {
    /** The fields [raw] sets that splice does not know, by name. A null asks for nothing. */
    public fun unknown(raw: JsonObject): List<String> =
        raw.entries.filter { it.value !is JsonNull && it.key !in KNOWN_FIELDS }.map { nameOf(it.key) }.distinct()

    /** A client's field name as a line may carry it: its own characters, cut, never a line break of its own. */
    private fun nameOf(field: String): String =
        field.take(MAX_FIELD_NAME_CHARS).map { if (it.isLetterOrDigit() || it in "_-.") it else '?' }.joinToString("")
}

private val KNOWN_FIELDS = setOf(
    "model", "messages", "system", "tools", "tool_choice", "thinking", "max_tokens", "stream", "metadata",
    "output_config", "output_format", "temperature", "top_p", "top_k", "service_tier", "speed", "cache_control",
    "stop_sequences", "container", "inference_geo", "user_profile_id", "workspace_id",
    // The effort and summary aliases a client may send in place of output_config.
    "reasoning", "effort", "reasoning_effort", "reasoning_summary",
    // Claude Code's record of its own previous message, which no model reads.
    "diagnostics",
    // Claude Code sends {"edits":[{"type":"clear_thinking_20251015","keep":"all"}]} on every turn: Anthropic's server
    // edits its own copy of the history, and a translated provider's history is the vendor's and splice's.
    "context_management",
)

// why: a field's name goes into daemon.log and the console; a client's names are a few dozen characters.
private const val MAX_FIELD_NAME_CHARS = 64
