// NEW: gateway-no-heads. The text edit behind the fix session's move: a value taken off its line in one table and put as
// `key = value` in another. The place is the one the file already uses: the table's own header, else the inline table
// (or the dotted keys) its parent assigns it as, else a new table at the end of the file. A table the file defines one
// way is never defined a second, which TOML refuses, and a line this cannot place with certainty is left untouched:
// the answer is null, and nothing is written. Unrelated fields and every other byte of the file stay as they were.
// Every line is read as part of its statement (TomlStatements): a value can run over several lines (a multi-line string,
// `"""` or `'''`, or an array), and a line inside one is text, never a table header or an assignment, however it reads:
// a `[providers.demo]` in a prompt's example is not that table.
package splice.topology.toml

import splice.core.topology.GatewayMove

public class TomlMove(private val lines: List<String>) {
    /** How the file defines a table whose parent it assigns it in: as an inline table, as dotted keys, or as something
     *  else (a scalar, which nothing can be added to). */
    private enum class Kind { INLINE, DOTTED, OTHER }

    /** The assignment at [index] of the table, the end of its section, and the name as the file spells it. */
    private data class Definition(val index: Int, val end: Int, val kind: Kind, val name: String)

    /** One `key = value` to put in the table, the value as the file wrote it, over every line it runs to. */
    private data class Entry(val key: String, val said: TomlStatements.Written) {
        /** Whether it can sit inside an inline table: on one line, with no comment it would lose there. */
        val inlinable: Boolean get() = '\n' !in said.value && said.tail.isEmpty()

        fun line(prefix: String = ""): String = "$prefix$key = ${said.value}${said.tail}"
    }

    private val statements = TomlStatements(lines)

    /** The proposed edit including companion keys, or null when the file cannot hold it as written. */
    public fun candidate(move: GatewayMove, line: Int?): List<String>? {
        val beside = move.companions.map { key -> line?.let { lineOf(key, it) } }
        val named = move.value?.let { TomlStatements.Written(it, "") } ?: valueAt(line)
        val values = listOf(named) + beside.map(::valueAt)
        if (values.any { it == null }) return null
        val entries = move.keys.zip(values) { key, said -> Entry(key, requireNotNull(said)) }
        val removed = if (move.keepsSource) emptySet() else setOfNotNull(line) + beside.filterNotNull()
        return of(move.table, entries, removed)
    }

    /** The value the assignment beginning on [line] (1-based) gives, when it begins one. */
    private fun valueAt(line: Int?): TomlStatements.Written? = line?.let { statements.value(it - 1) }

    /** The line (1-based) that assigns the bare [key] in the same section as [line], the table header above it down to
     *  the next, or null when that section assigns it on no line of its own. */
    private fun lineOf(key: String, line: Int): Int? {
        val at = line - 1
        if (at !in lines.indices) return null
        val start = (at downTo 0).firstOrNull(statements::header) ?: -1
        val end = (at + 1 until lines.size).firstOrNull(statements::header) ?: lines.size
        return (start + 1 until end).firstOrNull { index -> names(statements, index) == listOf(key) }?.plus(1)
    }

    /** [lines] with each of [entries] in [table] (a dotted path as TOML spells it), in order, and the statements that
     *  begin on the line numbers [removed] (1-based) taken out whole; null when the file defines [table] in a way this
     *  cannot add to with certainty. */
    private fun of(table: String, entries: List<Entry>, removed: Set<Int>): List<String>? {
        val kept = TomlStatements(lines.filterIndexed { index, _ -> statements.begins(index) + 1 !in removed })
        val path = TomlLine(table).dotted()
        val header = headerAt(kept, path)
        val moved = if (header >= 0) {
            kept.lines.take(header + 1) + entries.map { it.line() } + kept.lines.drop(header + 1)
        } else {
            placed(kept, path, table, entries)
        }
        return moved?.flatMap { it.split("\n") }
    }

    /** [entries] where the file defines the table [path] other than by its own header. */
    private fun placed(from: TomlStatements, path: List<String>, table: String, entries: List<Entry>): List<String>? {
        val found = definitionOf(from, path)
            ?: return from.lines + listOf("", "[$table]") + entries.map { it.line() }
        return when (found.kind) {
            Kind.INLINE -> entries.takeIf { all -> all.all(Entry::inlinable) }
                ?.let { inlined(from, found.index, it.joinToString(", ") { entry -> entry.line() }) }
            Kind.DOTTED -> dotted(from, found, path.last(), entries)
            Kind.OTHER -> null
        }
    }

    /** The line of the header `[path]`, however it is spelled (spacing, quoting), or -1. */
    private fun headerAt(from: TomlStatements, path: List<String>): Int = from.lines.indices.firstOrNull { index ->
        val header = if (from.header(index)) TomlLine(from.lines[index]).header() else null
        header != null && !header.isArrayTable && TomlLine(header.path).dotted() == path
    } ?: -1

    /** How the parent's section assigns the table [path] names, or null when it does not (the table is then new). */
    private fun definitionOf(from: TomlStatements, path: List<String>): Definition? {
        val parent = path.dropLast(1)
        val start = if (parent.isEmpty()) -1 else headerAt(from, parent)
        if (parent.isNotEmpty() && start < 0) return null
        val end = (start + 1 until from.lines.size).firstOrNull(from::header) ?: from.lines.size
        return (start + 1 until end).firstNotNullOfOrNull { index -> assignment(from, index, end, path.last()) }
    }

    /** The statement at [index] as a definition of [leaf], when it assigns that name (alone, or as the head of a dotted
     *  key). */
    private fun assignment(from: TomlStatements, index: Int, end: Int, leaf: String): Definition? {
        val equals = from.equalsAt(index)
        if (equals < 0) return null
        val line = from.lines[index]
        val key = line.substring(0, equals)
        val names = TomlLine(key).dotted()
        val inline = line.substring(equals + 1).trimStart().startsWith("{")
        return when {
            names.first() != leaf -> null
            names.size > 1 -> {
                val head = key.substring(0, TomlLine(key).indexOutsideQuotes('.'))
                Definition(index, end, Kind.DOTTED, head.trim())
            }
            inline -> Definition(index, end, Kind.INLINE, key.trim())
            else -> Definition(index, end, Kind.OTHER, key.trim())
        }
    }

    /** [entry] added inside the inline table the line at [index] assigns, with its other fields and comment kept. An
     *  inline table written over several lines is not one this edits. */
    private fun inlined(from: TomlStatements, index: Int, entry: String): List<String>? {
        if (from.end(index) != index) return null
        val line = from.lines[index]
        val scan = TomlLine(line)
        val open = scan.indexOutsideQuotes('{', scan.indexOutsideQuotes('='))
        val close = if (open < 0) -1 else from.valueEnd(index) - 1
        if (close <= open || line.getOrNull(close) != '}') return null
        val fields = line.substring(open + 1, close).trim().trimEnd(',').trim()
        val joined = if (fields.isEmpty()) entry else "$fields, $entry"
        val edited = line.substring(0, open + 1) + " $joined " + line.substring(close)
        return from.lines.take(index) + edited + from.lines.drop(index + 1)
    }

    /** `name.<entry>` for each of [entries], added after the last statement of the section that spells the table as
     *  dotted keys. */
    private fun dotted(from: TomlStatements, table: Definition, leaf: String, entries: List<Entry>): List<String> {
        val last = from.end((table.index until table.end).last { index -> names(from, index).firstOrNull() == leaf })
        return from.lines.take(last + 1) + entries.map { it.line("${table.name}.") } + from.lines.drop(last + 1)
    }

    /** The names the key of the assignment beginning at [index] spells, or none when it begins no assignment. */
    private fun names(from: TomlStatements, index: Int): List<String> {
        val equals = from.equalsAt(index)
        return if (equals > 0) TomlLine(from.lines[index].substring(0, equals)).dotted() else emptyList()
    }
}
