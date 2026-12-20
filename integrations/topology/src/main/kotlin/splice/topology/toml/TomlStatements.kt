package splice.topology.toml

import splice.core.topology.toml.TomlValue

/** A line index over the same value spans as TomlScan. A client file may not have passed a loader,
 * so only begin scanning a value after seeing an actual assignment outside of quotes. */
internal class TomlStatements(val lines: List<String>) {
    data class Written(val value: String, val tail: String)

    private val text = lines.joinToString("\n")
    private val values = TomlValue(text)
    private val offsets = IntArray(lines.size)
    private val first = IntArray(lines.size)
    private val last = IntArray(lines.size)
    private val stops = IntArray(lines.size)
    private val equals = IntArray(lines.size) { -1 }

    init {
        for (row in 1 until lines.size) offsets[row] = offsets[row - 1] + lines[row - 1].length + 1
        var row = 0
        while (row < lines.size) {
            val line = lines[row].trimStart()
            if (!line.startsWith('#') && !line.startsWith('[')) {
                equals[row] = TomlLine(lines[row]).indexOutsideQuotes('=')
            }
            val stop = if (equals[row] < 0) offsets[row] + lines[row].length else endOfValue(row)
            var end = row
            while (end < lines.lastIndex && offsets[end + 1] <= stop) end++
            for (at in row..end) {
                first[at] = row
                last[at] = end
            }
            stops[row] = stop - offsets[end]
            row = end + 1
        }
    }

    private fun endOfValue(row: Int): Int {
        var column = equals[row] + 1
        val line = lines[row]
        while (column < line.length && line[column].isWhitespace()) column++
        return values.end(offsets[row] + column)
    }

    fun header(index: Int): Boolean = first[index] == index && lines[index].trimStart().startsWith('[')

    fun equalsAt(index: Int): Int = equals.getOrNull(index) ?: -1

    fun begins(index: Int): Int = first[index]

    fun end(index: Int): Int = last[index]

    fun valueEnd(index: Int): Int = stops[index]

    fun value(index: Int): Written? {
        val equals = equalsAt(index)
        if (equals < 0) return null
        val end = last[index]
        val stop = stops[index]
        val value = text.substring(offsets[index] + equals + 1, offsets[end] + stop).trim()
        val tail = lines[end].substring(stop)
        return Written(value, tail.takeIf(String::isNotBlank).orEmpty()).takeIf { value.isNotEmpty() }
    }

    fun statements(tokens: TomlTokens): List<TomlStatement> = buildList {
        for (row in lines.indices) {
            if (first[row] != row) continue
            val header = if (header(row)) TomlLine(lines[row]).header() else null
            val original = lines.subList(row, last[row] + 1).joinToString("\n")
            add(
                TomlStatement(
                    original,
                    if (row == last[row]) original else joined(original),
                    header?.let { TomlLine(it.path).decodedPath() },
                    header?.isArrayTable == true,
                    equals[row],
                    tokens,
                ),
            )
        }
    }

    /** Client arrays are folded to a single line. Skip comments, never a hash inside a quoted value. */
    private fun joined(raw: String): String {
        val scan = TomlValue(raw)
        val clean = StringBuilder()
        var at = 0
        var closingLine = false
        while (at < raw.length) {
            when (raw[at]) {
                '"', '\'' -> {
                    val end = scan.string(at)
                    closingLine = closingLine || spansLines(raw, at, end)
                    clean.append(raw, at, end)
                    at = end
                }
                // The closing line of a multiline string retains its trailing comment in a client restriction.
                '#' -> {
                    val end = lineEnd(raw, at)
                    if (closingLine) clean.append(raw, at, end)
                    at = end
                }
                '\n' -> {
                    closingLine = false
                    clean.append(raw[at++])
                }
                else -> clean.append(raw[at++])
            }
        }
        val rows = clean.lines()
        return rows.first().trimEnd() + rows.drop(1).joinToString(" ", prefix = " ") { it.trim() }
    }

    private fun lineEnd(raw: String, at: Int): Int = raw.indexOf('\n', at).let { if (it < 0) raw.length else it }

    private fun spansLines(raw: String, start: Int, end: Int): Boolean = (start until end).any { raw[it] == '\n' }
}
