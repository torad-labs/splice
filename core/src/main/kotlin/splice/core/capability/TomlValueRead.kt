// NEW: one TOML value read as JSON, for the capability tables (CapabilityToml). :core is ktoml-free, and these
// tables need only TOML's value forms: strings, whole numbers, booleans, arrays and inline tables.
package splice.core.capability

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.topology.toml.TomlValue
import splice.core.util.HandledFailures

// why: TOML's `\uXXXX` escape names a code point in four hex digits.
private const val UNICODE_SHORT = 4

// why: TOML's `\UXXXXXXXX` escape names a code point in eight hex digits.
private const val UNICODE_LONG = 8

// why: the base those escape digits are written in.
private const val HEX = 16
private const val ESCAPE_DIGITS = "0123456789abcdefABCDEF"

/** What ends a bare number or boolean: a comma, the close of an array or inline table, a line break, a comment or a
 *  space. */
private const val INLINE_SCALAR_STOPS = ",]}\n\r# \t"
private const val SPACES = " \t#"
private const val BREAKS = "\n\r"
private const val NOT_A_VALUE = "not a TOML value"

/** A whole or decimal number as TOML writes one: no leading zero, and each `_` between two digits. */
private val NUMBER =
    Regex("[+-]?(?:0|[1-9][0-9]*(?:_[0-9]+)*)(?:\\.[0-9]+(?:_[0-9]+)*)?(?:[eE][+-]?[0-9]+(?:_[0-9]+)*)?")

/** Reads [text], one TOML value, to its JSON shape; null when it is not one TOML value this reader knows. Inside, a
 *  malformed value fails a `require`, and [read] turns that into null: the text itself is never repeated. */
public class TomlValueRead(private val text: String) {
    private var at = 0

    public fun read(): JsonElement? = try {
        val value = value()
        skip()
        value.takeIf { at == text.length }
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("toml_value_read.parse", failure)
        null
    }

    private fun value(): JsonElement {
        skip()
        return when (text.getOrNull(at)) {
            '"', '\'' -> JsonPrimitive(string())
            '[' -> array()
            '{' -> table()
            else -> scalar()
        }
    }

    private fun string(): String {
        val quote = text[at]
        val delimiter = "$quote$quote$quote"
        if (!text.startsWith(delimiter, at)) return if (quote == '"') basic() else literal()
        return multiline(quote, delimiter)
    }

    private fun multiline(quote: Char, delimiter: String): String {
        val end = TomlValue(text).string(at)
        at += delimiter.length
        val stop = end - delimiter.length
        require(stop >= at) { NOT_A_VALUE }
        require(text.startsWith(delimiter, stop)) { NOT_A_VALUE }
        if (text.startsWith("\r\n", at)) at++
        if (text.getOrNull(at) == '\n') at++
        val result = buildString {
            while (at < stop) {
                val ch = text[at++]
                when {
                    quote == '"' && ch == '\\' -> append(continuedOrEscaped())
                    ch == '\r' && text.getOrNull(at) == '\n' -> Unit
                    else -> append(ch)
                }
            }
        }
        require(at == stop) { NOT_A_VALUE }
        at = end
        return result
    }

    private fun continuedOrEscaped(): String {
        if (text.getOrNull(at) !in listOf(' ', '\t', '\r', '\n')) return escape()
        while (at < text.length && text[at] in " \t") at++
        require(at < text.length && text[at] in BREAKS) { NOT_A_VALUE }
        while (at < text.length && text[at] in " \t\r\n") at++
        return ""
    }

    private fun basic(): String {
        require(!text.startsWith("\"\"\"", at)) { NOT_A_VALUE }
        val out = StringBuilder()
        at++
        while (true) {
            val c = text.getOrNull(at++)
            require(c != null && c != '\n') { NOT_A_VALUE }
            if (c == '"') return out.toString()
            out.append(if (c == '\\') escape() else c.toString())
        }
    }

    private fun escape(): String = when (val ch = text.getOrNull(at++)) {
        'b' -> "\b"
        'f' -> "\u000c"
        'n' -> "\n"
        't' -> "\t"
        'r' -> "\r"
        '"', '\\' -> ch.toString()
        'u', 'U' -> code(ch)
        else -> throw IllegalArgumentException(NOT_A_VALUE)
    }

    private fun code(escape: Char): String {
        val digits = if (escape == 'u') UNICODE_SHORT else UNICODE_LONG
        require(at + digits <= text.length) { NOT_A_VALUE }
        val code = text.substring(at, at + digits)
        require(code.all { it in ESCAPE_DIGITS }) { NOT_A_VALUE }
        val point = code.toIntOrNull(HEX)
        require(point != null && Character.isValidCodePoint(point)) { NOT_A_VALUE }
        require(point !in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code) { NOT_A_VALUE }
        at += digits
        return String(Character.toChars(point))
    }

    private fun literal(): String {
        val end = text.indexOf('\'', at + 1)
        require(!text.startsWith("'''", at) && end > 0) { NOT_A_VALUE }
        val out = text.substring(at + 1, end)
        require('\n' !in out) { NOT_A_VALUE }
        at = end + 1
        return out
    }

    private fun array(): JsonElement {
        at++
        val items = mutableListOf<JsonElement>()
        skip(newlines = true)
        while (text.getOrNull(at) != ']') {
            items += value()
            skip(newlines = true)
            separator(']')
            skip(newlines = true)
        }
        at++
        return JsonArray(items)
    }

    private fun table(): JsonElement {
        at++
        val keys = LinkedHashMap<String, JsonElement>()
        skip()
        while (text.getOrNull(at) != '}') {
            val key = key()
            skip()
            require(text.getOrNull(at) == '=') { NOT_A_VALUE }
            at++
            require(key !in keys) { NOT_A_VALUE }
            keys[key] = value()
            skip()
            separator('}')
            skip()
        }
        at++
        return JsonObject(keys)
    }

    /** A comma steps over, and anything but [close] there is not a value. */
    private fun separator(close: Char) {
        if (text.getOrNull(at) == ',') at++ else require(text.getOrNull(at) == close) { NOT_A_VALUE }
    }

    private fun key(): String = when (text.getOrNull(at)) {
        '"' -> basic()
        '\'' -> literal()
        else -> {
            val start = at
            while (at < text.length && bare(text[at])) at++
            text.substring(start, at).also { require(it.isNotEmpty()) { NOT_A_VALUE } }
        }
    }

    private fun bare(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '-'

    private fun scalar(): JsonElement {
        val start = at
        while (at < text.length && text[at] !in INLINE_SCALAR_STOPS) at++
        return when (val token = text.substring(start, at)) {
            "true" -> JsonPrimitive(true)
            "false" -> JsonPrimitive(false)
            else -> number(token)
        }
    }

    private fun number(token: String): JsonPrimitive {
        require(NUMBER.matches(token)) { NOT_A_VALUE }
        val digits = token.replace("_", "")
        return digits.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(digits.toDouble())
    }

    /** Spaces and tabs, and in an array line breaks too. A comment runs to its line's end. */
    private fun skip(newlines: Boolean = false) {
        val stops = if (newlines) SPACES + BREAKS else SPACES
        while (at < text.length && text[at] in stops) at = past(at)
    }

    /** Past one space, or past a comment to its line's end. */
    private fun past(from: Int): Int {
        if (text[from] != '#') return from + 1
        val end = text.indexOf('\n', from)
        return if (end < 0) text.length else end
    }
}
