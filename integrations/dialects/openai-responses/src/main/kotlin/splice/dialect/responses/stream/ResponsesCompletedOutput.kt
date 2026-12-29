package splice.dialect.responses.stream

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

/** Item completion owns history. Sparse terminal arrays cannot erase already completed items. */
internal class ResponsesCompletedOutput {
    private val items = mutableListOf<JsonObject>()
    private val seen = mutableSetOf<String>()
    var retainedChars: Long = 0
        private set

    fun collect(item: JsonObject?, enabled: Boolean = true) {
        if (item == null || !enabled) return
        val id = identity(item)
        if (id != null && !seen.add(id)) return
        items += item
        if (JsonScalars.str(item, "type") !in setOf("reasoning", "message")) {
            retainedChars += JsonWire.string(item).length
        }
    }

    fun snapshot(terminal: JsonObject?): List<JsonObject> {
        val output = (terminal?.get("output") as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        // Native Core records OutputItemDone as it arrives; a stream slot can finish after a later slot.
        val observed = items.toList()
        if (output.isEmpty()) return observed
        // Terminal-only fallbacks append; an indexed terminal array cannot move completed history.
        return observed + output.filter { identity(it) !in seen && it !in observed }
    }

    private fun identity(item: JsonObject): String? = JsonScalars.str(item, "id")
        ?: JsonScalars.str(item, "call_id")
}
