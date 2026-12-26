package splice.topology.toml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.topology.toml.TomlKeys

/** TOML spelling shared by document patches and individual generated sections. */
public class TomlEmit(private val keys: TomlKeys) {
    public fun key(name: String): String = keys.render(name)

    internal fun inline(value: JsonElement): String = when (value) {
        is JsonObject -> if (value.isEmpty()) "{}" else value.entries.joinToString(", ", "{ ", " }") { pair(it) }
        is JsonArray -> array(value)
        is JsonPrimitive -> if (value.isString) "\"${keys.escape(value.content)}\"" else value.content
    }

    public fun line(key: List<String>, value: JsonElement): String = "${keys.path(key)} = ${inline(value)}\n"

    /** A new table and its sub-tables, as sections separated by a blank line. A table holding only
     *  sub-tables gets no header of its own (`[projects]` above `[projects."/repo"]` says nothing). */
    internal fun table(path: List<String>, table: JsonObject): String {
        val (tables, values) = table.entries.partition { it.value is JsonObject }
        val own = values.isNotEmpty() || tables.isEmpty()
        val head = "[${keys.path(path)}]\n" + values.joinToString("") { line(listOf(it.key), it.value) }
        val subs = tables.map { table(path + it.key, it.value.jsonObject) }
        return (if (own) listOf(head) + subs else subs).joinToString("\n")
    }

    /** An array of tables as `[[path]]` sections, one per element. */
    internal fun arrayTables(path: List<String>, elements: List<JsonObject>): String =
        elements.joinToString("\n") { element ->
            "[[${keys.path(path)}]]\n" + element.entries.joinToString("") { line(listOf(it.key), it.value) }
        }

    private fun pair(entry: Map.Entry<String, JsonElement>): String =
        "${keys.render(entry.key)} = ${inline(entry.value)}"

    private fun array(value: JsonArray): String {
        val tables = value.any { it is JsonObject }
        return if (tables) {
            value.joinToString("", "[\n", "]") { "  ${inline(it)},\n" }
        } else {
            value.joinToString(", ", "[", "]") { inline(it) }
        }
    }
}
