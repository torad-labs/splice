package splice.dialect.responses.reasoning

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Finds a held native item among a terminal's: by its id, or by its exact text when it has none. */
internal class ResponsesNativeMatching {
    fun identity(item: JsonObject): JsonElement = item["id"] ?: item

    /** Exact text is an anchor only when unique on both sides; known anchors must retain their order. */
    fun anonymous(held: List<JsonObject>, terminal: List<JsonObject>): Map<JsonObject, JsonObject> {
        val anonymous = held.filter { JsonScalars.str(it, "id") == null }.groupBy(::messageKey)
        val candidates = terminal.groupBy(::messageKey)
        return anonymous.filterKeys { it != null }.filterValues { it.size == 1 }.mapNotNull { (key, entries) ->
            candidates[key]?.singleOrNull()?.let { it to entries.single() }
        }.toMap()
    }

    private fun messageKey(item: JsonObject): String? =
        if (JsonScalars.str(item, "type") == NATIVE_MESSAGE_TYPE && JsonScalars.str(item, "role") == "assistant") {
            ResponsesMessageText.text(item).takeIf { it.isNotEmpty() }
        } else {
            null
        }
}
