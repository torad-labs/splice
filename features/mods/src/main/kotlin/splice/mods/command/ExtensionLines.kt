// NEW: Jan 2, 2027. One catalog: `splice mod list` prints every entry `GET /api/mods` lists, so the command, the
// route and the console show one list. A TypeScript mod keeps the line it had (ModLines); this writes the line of a
// mode and of a capability, and under every entry how it runs and where it is declared, in the route's own words.
package splice.mods.command

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.mods.EXTENSION_DECLARED_FIELD
import splice.mods.EXTENSION_KIND_FIELD
import splice.mods.EXTENSION_RUNS_FIELD
import splice.mods.ExtensionKind

/** Who a mode is offered to, as its `callers` names them, in a person's words. */
private val CALLER_WORDS = mapOf(
    "desktop" to "Claude Desktop",
    "door" to "claude on the door",
    "head" to "the terminal's own sessions",
)

/** The lines of the catalog's entries that are not TypeScript mods, and what every entry says of itself. */
internal class ExtensionLines {
    /** Whether [row] is a TypeScript mod: it says so, or it comes from a Splice that lists nothing else. */
    fun isMod(row: JsonObject): Boolean = kind(row).let { it.isEmpty() || it == ExtensionKind.MOD.wire }

    /** The line of a mode or a capability. */
    fun line(row: JsonObject): String {
        val name = value(row, "name")
        val project = value(row, "project").takeIf(String::isNotBlank)?.let { " (project $it)" }.orEmpty()
        return when (kind(row)) {
            ExtensionKind.MODE.wire -> "$name$project: mode (${value(row, "kind")}); ${modeState(row)}"
            ExtensionKind.CAPABILITY.wire -> "$name: capability; ${capabilityState(row)}"
            else -> "$name: ${kind(row)}"
        }
    }

    /** How [row] runs and where it is declared, indented under its line; empty from a Splice that does not say. */
    fun about(row: JsonObject): String {
        val runs = value(row, EXTENSION_RUNS_FIELD)
        val declared = (row[EXTENSION_DECLARED_FIELD] as? JsonObject)?.let { value(it, "text") }.orEmpty()
        val parts = listOfNotNull(
            runs.takeIf(String::isNotBlank)?.let { "Runs as $it." },
            declared.takeIf(String::isNotBlank)?.let { "Declared in $it." },
        )
        return if (parts.isEmpty()) "" else "\n  " + parts.joinToString(" ")
    }

    /** A mode is on for every session, on for the callers and providers named, or off; a provider the mode is never
     *  offered on is left out. */
    private fun modeState(row: JsonObject): String {
        val heads = states(row, "heads")
        val everywhere = (row["on"] as? JsonObject)?.get("value") == JsonPrimitive(true)
        val on = heads.filter { it.on }.map { it.name }
        val off = heads.filter { !it.on && !it.never }.map { it.name }
        val callers = states(row, "callers").filter { it.on }.map { CALLER_WORDS[it.name] ?: it.name }
        val state = when {
            everywhere && off.isEmpty() -> "on"
            everywhere -> "on; off for ${off.joinToString(", ")}"
            (callers + on).isEmpty() -> "off"
            else -> "on for ${(callers + on).joinToString(", ")}"
        }
        val taken = row["server_taken"] == JsonPrimitive(true)
        return if (taken) "$state; not served: an MCP server of your own has its name" else state
    }

    private fun capabilityState(row: JsonObject): String {
        val heads = (row["heads"] as? JsonArray).orEmpty().map { text(JsonScalars.strOrEmpty(it)) }
        return if (heads.isEmpty()) "off" else "on for ${heads.joinToString(", ")}"
    }

    private fun states(row: JsonObject, key: String): List<Offered> =
        (row[key] as? JsonObject).orEmpty().mapNotNull { (name, state) ->
            (state as? JsonObject)?.let {
                Offered(text(name), it["on"] == JsonPrimitive(true), JsonScalars.str(it, "from") == "never")
            }
        }

    private fun kind(row: JsonObject): String = value(row, EXTENSION_KIND_FIELD)

    private fun value(row: JsonObject, key: String): String = text(JsonScalars.str(row, key).orEmpty())

    private fun text(value: String): String = value.map { if (it.isISOControl()) ' ' else it }.joinToString("")

    private data class Offered(val name: String, val on: Boolean, val never: Boolean)
}
