// NEW: renders a whole JSON tree as TOML text for the install canary's scratch config. Arrays of objects become
// `[[path]]` sections (the shape splice.toml uses for providers' models and upstreams); every other value rides one
// `key = value` line through [TomlEmit.inline].
package splice.topology.toml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.core.topology.toml.TomlKeys

internal class TomlDocument(private val keys: TomlKeys, private val emit: TomlEmit) {
    fun render(root: JsonObject): String = buildString { section(this, emptyList(), root) }

    private fun section(out: StringBuilder, path: List<String>, table: JsonObject) {
        val values = table.entries.filter { !isNested(it.value) }
        val objects = table.entries.mapNotNull { entry ->
            (entry.value as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { entry.key to it }
        }
        val arrays = table.entries.mapNotNull { entry ->
            tableArray(entry.value)?.let { entry.key to it }
        }
        if (path.isNotEmpty() && values.isNotEmpty()) {
            out.append('\n').append('[').append(keys.path(path)).append("]\n")
            values.forEach { out.append(emit.line(listOf(it.key), it.value)) }
        }
        objects.forEach { (key, nested) -> section(out, path + key, nested) }
        arrays.forEach { (key, array) -> arrayTables(out, path + key, array) }
    }

    private fun arrayTables(out: StringBuilder, path: List<String>, array: JsonArray) {
        array.filterIsInstance<JsonObject>().forEach { element ->
            out.append('\n').append("[[").append(keys.path(path)).append("]]\n")
            element.entries.filter { it.value !is JsonNull }.forEach { out.append(emit.line(listOf(it.key), it.value)) }
        }
    }

    private fun isNested(value: JsonElement): Boolean = value is JsonObject || tableArray(value) != null

    private fun tableArray(value: JsonElement): JsonArray? = (value as? JsonArray)?.takeIf { array ->
        array.isNotEmpty() && array.all { it is JsonObject }
    }
}
