// NEW: V4-128 — the statements of a TOML file and where each value ends, read only as far as the
// topology writer edits. Split from TopologyWriter.kt by concern (concentration, 2026-09-18); that
// file's header states what the edits are and why the output is verified.
package splice.core.topology.toml

// why: the length of TOML's triple-quote delimiter, used to step over both ends of a multi-line
// string. Named because `start + 3` at the open and `at += 3` at the close read as two numbers.
private const val TRIPLE = 3
private const val SCALAR_STOPS = "\n\r#"
private const val BARE_PUNCTUATION = "_-"
private const val STRING_QUOTES = "\"'"

public enum class TomlKind { TABLE, ARRAY_TABLE, KEY }

/** One statement: its kind, its full dotted path (a key's includes its table's), the range it
 *  occupies including its line break, for a KEY the range of its value alone, and how many of the
 *  path's segments its table header contributed. One that is not [closed] has a quote or bracket nothing closes, so it
 *  may have run over the statements after it. One that is not [named] lacks a name in its path, as `a..b` does, where
 *  the path holds an empty one; a quoted empty name is a name. */
public data class TomlEntry(
    val kind: TomlKind,
    val path: List<String>,
    val start: Int,
    val end: Int,
    val valueStart: Int = end,
    val valueEnd: Int = end,
    val tableDepth: Int = path.size,
    val closed: Boolean = true,
    val named: Boolean = true,
) {
    /** The line of [text], from 1, the statement starts on. */
    internal fun line(text: String): Int = 1 + (0 until start).count { text[it] == '\n' }

    /** The statement's characters in [chars] as spaces, its line breaks kept, so every other line keeps its number. */
    internal fun blank(chars: CharArray) {
        for (at in start until end) if (chars[at] != '\n' && chars[at] != '\r') chars[at] = ' '
    }
}

/** Where a TOML value ends, from its first character: strings, arrays and inline tables nest. */
public class TomlValue(private val text: String) {

    public fun end(start: Int): Int = when (text.getOrNull(start)) {
        '[', '{' -> nested(start)
        '"', '\'' -> string(start)
        else -> scalar(start)
    }

    /** Whether every string and bracket of the value at [start] is closed: a one-line string on its own line, the
     *  others before the file ends. */
    public fun closed(start: Int): Boolean = when (text.getOrNull(start)) {
        '[', '{' -> nestedCloses(start)
        '"', '\'' -> stringCloses(start)
        else -> true
    }

    private fun stringCloses(start: Int): Boolean {
        val quote = text[start]
        val triple = "$quote$quote$quote"
        val multiline = text.startsWith(triple, start)
        val delimiter = if (multiline) triple else "$quote"
        var at = start + delimiter.length
        while (at < text.length && !text.startsWith(delimiter, at)) at += step(at, quote)
        val found = text.startsWith(delimiter, at)
        return found && (multiline || '\n' !in text.substring(start, at))
    }

    private fun nestedCloses(start: Int): Boolean {
        var depth = 0
        var at = start
        do {
            val char = text[at]
            if (char in STRING_QUOTES && !stringCloses(at)) return false
            at = past(at, char)
            depth += deeper(char)
        } while (depth > 0 && at < text.length)
        return depth == 0
    }

    public fun closeQuote(start: Int, quote: Char): Int {
        var at = start + 1
        while (at < text.length && text[at] != quote) at += step(at, quote)
        return minOf(at + 1, text.length)
    }

    public fun string(start: Int): Int {
        val quote = text[start]
        val triple = text.startsWith("$quote$quote$quote", start)
        return if (triple) tripleEnd(start, quote) else closeQuote(start, quote)
    }

    /** A backslash in a basic (double-quoted) string escapes the next character; literal strings have no escapes. */
    private fun step(at: Int, quote: Char): Int = if (quote == '"' && text[at] == '\\') 2 else 1

    private fun tripleEnd(start: Int, quote: Char): Int {
        val delimiter = "$quote$quote$quote"
        var at = start + TRIPLE
        while (at < text.length && !text.startsWith(delimiter, at)) at += step(at, quote)
        at += TRIPLE
        while (at < text.length && text[at] == quote) at++
        return minOf(at, text.length)
    }

    /** An array or inline table: to the bracket that closes the one at [start], stepping over strings
     *  and comments whole, since either may hold a bracket. */
    private fun nested(start: Int): Int {
        var depth = 0
        var at = start
        do {
            val char = text[at]
            at = past(at, char)
            depth += deeper(char)
        } while (depth > 0 && at < text.length)
        return at
    }

    /** How much deeper [char] takes a value: a bracket that opens one, or closes it. */
    private fun deeper(char: Char): Int = when (char) {
        '[', '{' -> 1
        ']', '}' -> -1
        else -> 0
    }

    private fun past(at: Int, char: Char): Int = when (char) {
        '"', '\'' -> string(at)
        '#' -> text.indexOf('\n', at).let { if (it < 0) text.length else it }
        else -> at + 1
    }

    private fun scalar(start: Int): Int {
        var at = start
        while (at < text.length && text[at] !in SCALAR_STOPS) at++
        while (at > start && text[at - 1].isWhitespace()) at--
        return at
    }
}

/** The statements of a TOML file, in order. A line with no `=` is a key with no value, and ends with its line. */
public class TomlScan(private val text: String) {
    private val keys = TomlKeys()
    private val values = TomlValue(text)
    private var at = 0
    private var table: List<String> = emptyList()
    private var named = true

    public fun entries(): List<TomlEntry> {
        val out = mutableListOf<TomlEntry>()
        while (at < text.length) {
            val lineStart = at
            skipSpace()
            when (text.getOrNull(at)) {
                null, '\n', '\r', '#' -> at = lineEnd(at)
                '[' -> out += header(lineStart)
                else -> out += key(lineStart)
            }
        }
        return out
    }

    private fun header(lineStart: Int): TomlEntry {
        val array = text.startsWith("[[", at)
        at += if (array) 2 else 1
        table = segments()
        val closed = text.startsWith(if (array) "]]" else "]", at) && '\n' !in text.substring(lineStart, at)
        at = lineEnd(at)
        val kind = if (array) TomlKind.ARRAY_TABLE else TomlKind.TABLE
        return TomlEntry(kind, table, lineStart, at, closed = closed, named = named)
    }

    private fun key(lineStart: Int): TomlEntry {
        val path = table + segments()
        val oneLine = '\n' !in text.substring(lineStart, at)
        val assigned = text.getOrNull(at) == '='
        if (assigned) at++
        skipSpace()
        val valueStart = at
        val valueEnd = if (assigned) values.end(at) else at
        val closed = oneLine && (!assigned || values.closed(valueStart))
        at = lineEnd(valueEnd)
        return TomlEntry(TomlKind.KEY, path, lineStart, at, valueStart, valueEnd, table.size, closed, named)
    }

    /** The dotted name here, leaving in [named] whether each of its parts is one. */
    private fun segments(): List<String> {
        val out = mutableListOf<String>()
        named = true
        do {
            skipSpace()
            val begin = at
            at = when (text.getOrNull(at)) {
                '"', '\'' -> values.closeQuote(at, text[at])
                else -> bareEnd(at)
            }
            if (at == begin) named = false
            out += keys.unquote(text.substring(begin, at))
            skipSpace()
            val dotted = text.getOrNull(at) == '.'
            if (dotted) at++
        } while (dotted)
        return out
    }

    private fun bareEnd(start: Int): Int {
        var end = start
        while (end < text.length && isBare(text[end])) end++
        return end
    }

    private fun isBare(char: Char): Boolean = char.isLetterOrDigit() || char in BARE_PUNCTUATION

    private fun skipSpace() {
        while (at < text.length && text[at] in " \t") at++
    }

    private fun lineEnd(from: Int): Int = text.indexOf('\n', from).let { if (it < 0) text.length else it + 1 }
}
