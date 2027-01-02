// NEW: gateway Responses. A provider's own row in Codex's list shape is passed on to Codex (CodexModelList), and the
// provider writes it for the newest client: splice asks the ChatGPT backend for its list as a client newer than any
// (CODEX_LIST_CLIENT_VERSION), whichever client then asks the gateway. Codex takes a list whole or not at all, so one
// value in one row that the asking Codex does not know costs it every model the gateway serves.
//
// This is what a row may carry and still be taken, as Codex 0.180.0 answered when it was asked (`codex debug models`
// against a list with one field changed at a time, Jan 1, 2027):
// - The fields below that name one of a fixed set of values cost the list on any other value. A value outside the set
//   is left out: each of those fields but `shell_type` may be absent, and `shell_type` is then filled like any
//   required field a row lacks.
// - `input_modalities` and `service_tiers` cost the list on one entry Codex cannot read, so such an entry is left out.
// - A reasoning level without a `description` costs the list, so one is written. A level Codex has no name for does
//   not: it is kept, since the provider that listed it takes it.
// - A required field of the wrong type costs the list, so it is left out and filled.
// A field Codex does not know is ignored by it and passed on.
//
// A newer Codex may take more values than these. Until this file names them, a row that carries one loses that field
// and keeps its model in the list.
package splice.desktop.catalog

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

internal class CodexRowValues {
    /** [row] without anything that would cost Codex the list. */
    fun taken(row: Map<String, JsonElement>): Map<String, JsonElement> {
        val kept = LinkedHashMap(row)
        ONE_OF.forEach { (field, names) -> if (text(kept[field]) !in names) kept.remove(field) }
        FLAGS.forEach { field -> if (!flag(kept[field])) kept.remove(field) }
        if (!number(kept[CODEX_CONTEXT_WINDOW])) kept.remove(CODEX_CONTEXT_WINDOW)
        if (!truncates(kept[CODEX_TRUNCATION])) kept.remove(CODEX_TRUNCATION)
        readable(kept)
        return kept
    }

    /** Each list of [row] with the entries Codex can read. */
    private fun readable(row: MutableMap<String, JsonElement>) {
        listed(row, CODEX_MODALITIES)?.let { list ->
            row[CODEX_MODALITIES] = JsonArray(list.filter { text(it) in MODALITIES })
        }
        listed(row, CODEX_TOOLS)?.let { row[CODEX_TOOLS] = JsonArray(it.filter { e -> text(e) != null }) }
        listed(row, CODEX_SERVICE_TIERS)?.let { row[CODEX_SERVICE_TIERS] = JsonArray(it.filter(::tier)) }
        listed(row, REASONING_LEVELS)?.let { row[REASONING_LEVELS] = JsonArray(it.mapNotNull(::described)) }
    }

    /** Reasoning level [effort] as Codex lists one: it takes no level without a description. */
    fun level(effort: String): JsonObject = buildJsonObject {
        put(CODEX_EFFORT, effort)
        put(CODEX_DESCRIPTION, "$effort reasoning")
    }

    /** [row]'s list [field], for its entries to be read one by one; a value that is no list is left out of [row]. */
    private fun listed(row: MutableMap<String, JsonElement>, field: String): JsonArray? {
        val list = row[field] as? JsonArray
        if (list == null) row.remove(field)
        return list
    }

    private fun described(entry: JsonElement): JsonElement? {
        val level = entry as? JsonObject ?: return null
        val effort = text(level[CODEX_EFFORT]) ?: return null
        return if (text(level[CODEX_DESCRIPTION]) != null) level else JsonObject(level + level(effort))
    }

    private fun tier(entry: JsonElement): Boolean = entry is JsonObject && TIER_FIELDS.all { text(entry[it]) != null }

    private fun truncates(value: JsonElement?): Boolean =
        value is JsonObject && text(value[TRUNCATION_MODE]) in TRUNCATION_MODES && number(value[TRUNCATION_LIMIT])

    private fun text(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun flag(value: JsonElement?): Boolean =
        value is JsonPrimitive && !value.isString && value.booleanOrNull != null

    private fun number(value: JsonElement?): Boolean =
        value is JsonPrimitive && !value.isString && value.doubleOrNull != null
}

internal const val SHELL_TYPE = "shell_type"
internal const val REASONING_LEVELS = "supported_reasoning_levels"
internal const val CODEX_EFFORT = "effort"
internal const val CODEX_DESCRIPTION = "description"
internal const val CODEX_CONTEXT_WINDOW = "context_window"
internal const val CODEX_TRUNCATION = "truncation_policy"
internal const val TRUNCATION_MODE = "mode"
internal const val TRUNCATION_LIMIT = "limit"
internal const val CODEX_IN_API = "supported_in_api"
internal const val CODEX_VERBOSITY = "support_verbosity"
internal const val CODEX_TOOLS = "experimental_supported_tools"
private const val CODEX_MODALITIES = "input_modalities"
private const val CODEX_SERVICE_TIERS = "service_tiers"

/** The fields that name one of a fixed set, with the values Codex 0.180.0 takes in each. */
private val ONE_OF: Map<String, Set<String>> = mapOf(
    SHELL_TYPE to setOf("unified_exec", "default", "local", "shell_command", "disabled"),
    "default_reasoning_summary" to setOf("auto", "concise", "detailed", "none"),
    "default_verbosity" to setOf("low", "medium", "high"),
    "apply_patch_tool_type" to setOf("freeform"),
    "web_search_tool_type" to setOf("text", "text_and_image"),
)
private val FLAGS = setOf(CODEX_IN_API, CODEX_VERBOSITY)
private val MODALITIES = setOf("text", "image", "audio")
private val TRUNCATION_MODES = setOf("tokens", "bytes")
private val TIER_FIELDS = listOf("id", "name", CODEX_DESCRIPTION)
