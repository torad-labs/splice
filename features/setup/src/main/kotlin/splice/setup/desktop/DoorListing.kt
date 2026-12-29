package splice.setup.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars

/** The door's models and the providers left out of it, as `splice desktop` and `splice claude` both list them. */
internal class DoorListing(private val out: TerminalOutput) {
    /** What [state] serves under [heading], or [none] with no model, and what is left out and why. */
    fun lines(state: JsonObject, heading: String, none: String) {
        val models = rows(state, "models")
        out.line(if (models.isEmpty()) none else heading)
        models.forEach { out.line("  ${text(it, "model")}  ${text(it, "label")}  (${text(it, "provider")})") }
        val left = rows(state, "left_out")
        if (left.isNotEmpty()) out.line("Left out:")
        left.forEach { out.line("  ${text(it, "provider")}: ${text(it, "reason")}") }
    }

    private fun rows(state: JsonObject, key: String): List<JsonObject> =
        (state[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun text(from: JsonObject, key: String): String = JsonScalars.str(from, key).orEmpty()
}
