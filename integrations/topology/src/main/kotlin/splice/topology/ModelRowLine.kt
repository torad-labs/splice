// NEW: the line a finding about one provider model row sits on (fail-closed boot, v0.4.0 section 10). A row is an
// array-of-tables entry, `[[providers.<p>.models]]` with `id = "<id>"`, which a dotted key path cannot name, so the
// finding names it as `providers.<p>.models[<id>]`, with `.<key>` after it for one setting of that row.
package splice.topology

import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.TomlValueRead
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKind
import splice.core.topology.toml.TomlScan

internal class ModelRowLine {
    private val path = Regex("""^providers\.([^.\[]+)\.models\[(.+)]((?:\.\w+)?)$""")

    /** The line of [findingPath]'s key inside its row, else the row's header line; null when [findingPath] names no
     *  row or the file holds no such row. */
    fun of(text: String, findingPath: String): Int? {
        val (provider, id, key) = path.matchEntire(findingPath)?.destructured ?: return null
        val table = listOf("providers", provider, "models")
        val entries = TomlScan(text).entries()
        return entries.withIndex()
            .filter { (_, entry) -> entry.kind == TomlKind.ARRAY_TABLE && entry.path == table }
            .map { (at, header) -> Row(text, header, entries.drop(at + 1).takeWhile { it.kind == TomlKind.KEY }) }
            .firstOrNull { it.id == id }?.lineOf(key.removePrefix("."))
    }

    /** One `[[providers.<p>.models]]` entry of [text]: its header and its own keys. */
    private class Row(private val text: String, private val header: TomlEntry, private val keys: List<TomlEntry>) {
        val id: String? = stated("id")
            ?.let { TomlValueRead(text.substring(it.valueStart, it.valueEnd)).read() as? JsonPrimitive }?.content

        fun lineOf(key: String): Int = text.substring(0, (stated(key) ?: header).start).count { it == '\n' } + 1

        private fun stated(key: String): TomlEntry? = keys.lastOrNull { it.path == header.path + key }
    }
}
