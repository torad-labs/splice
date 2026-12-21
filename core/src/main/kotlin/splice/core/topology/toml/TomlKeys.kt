// NEW: V4-128 — TOML key spelling and the JSON-to-TOML emitter the topology writer composes with.
// Split from TopologyWriter.kt by concern (concentration, 2026-09-18); that file's header states
// what the edits are and why the output is verified.
package splice.core.topology.toml

// Key spelling: how a TOML key compares, renders and escapes, and the canonical JSON tree.

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val CONTROL_LIMIT = ' '

/** Key spelling: how a TOML key compares, renders and escapes, and the canonical JSON tree. */
public class TomlKeys(private val controls: Controls = Controls.UNICODE) {
    /** Topology escapes all controls, while clients that only read short escapes use \\r for carriage return. */
    public enum class Controls { UNICODE, SHORT }

    private val bare = Regex("[A-Za-z0-9_-]+")

    /** One layer of TOML quoting removed. ktoml hands a quoted key back WITH its quotes (see
     *  ProviderConfig.staticHeaders), so both spellings of one key must compare equal. */
    public fun unquote(raw: String): String {
        val wrapped = raw.length > 1 && raw.first() in "\"'"
        val quoted = wrapped && raw.last() == raw.first()
        return if (quoted) raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\") else raw
    }

    public fun render(key: String): String = if (bare.matches(key)) key else "\"${escape(key)}\""

    public fun path(path: List<String>): String = path.joinToString(".", transform = ::render)

    public fun escape(text: String): String = buildString {
        text.forEach { char ->
            when {
                char == '\\' -> append("\\\\")
                char == '"' -> append("\\\"")
                char == '\n' -> append("\\n")
                char == '\t' -> append("\\t")
                char < CONTROL_LIMIT -> append(control(char))
                else -> append(char)
            }
        }
    }

    private fun control(char: Char): String = when (controls) {
        Controls.UNICODE -> "\\u%04x".format(char.code)
        Controls.SHORT -> if (char == '\r') "\\r" else "\\u%04x".format(char.code)
    }

    public fun canonical(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.associate { (key, value) -> unquote(key) to canonical(value) })
        is JsonArray -> JsonArray(element.map(::canonical))
        is JsonPrimitive -> element
    }

    public fun at(tree: JsonElement?, path: List<String>): JsonElement? =
        path.fold(tree) { node, key -> (node as? JsonObject)?.get(key) }

    public fun firstDifference(a: JsonElement?, b: JsonElement?, path: List<String>): List<String>? {
        if (a == b) return null
        if (a !is JsonObject || b !is JsonObject) return path
        return (a.keys + b.keys).firstNotNullOfOrNull { firstDifference(a[it], b[it], path + it) }
    }

    public fun isPrefix(prefix: List<String>, path: List<String>): Boolean =
        prefix.size <= path.size && path.subList(0, prefix.size) == prefix
}
