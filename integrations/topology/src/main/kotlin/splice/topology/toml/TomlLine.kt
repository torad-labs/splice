package splice.topology.toml

private const val HEADER_FORBIDDEN_CHARS = "[],"

internal data class TomlHeaderMatch(val path: String, val isArrayTable: Boolean)

/** Lexical operations on a single statement, never a line inside a multiline value. */
internal class TomlLine(private val text: String) {
    fun stripComment(): String = indexOutsideQuotes('#').let { if (it < 0) text else text.substring(0, it) }

    fun indexOutsideQuotes(wanted: Char, from: Int = 0): Int {
        val state = TomlQuoteState()
        for (at in text.indices) {
            if (!state.advance(text[at])) continue
            if (at >= from && text[at] == wanted) return at
        }
        return -1
    }

    fun indexOfTopLevel(target: Char): Int {
        val state = TomlQuoteState()
        var depth = 0
        for (i in text.indices) {
            val ch = text[i]
            if (!state.advance(ch)) continue
            if (ch == target && depth == 0) return i
            depth += depthDelta(ch)
        }
        return -1
    }

    fun splitTopLevel(sep: Char): List<String> {
        val parts = mutableListOf<String>()
        val state = TomlQuoteState()
        var start = 0
        var depth = 0
        for (i in text.indices) {
            val ch = text[i]
            if (!state.advance(ch)) continue
            if (ch == sep && depth == 0) {
                parts.add(text.substring(start, i))
                start = i + 1
            } else {
                depth += depthDelta(ch)
            }
        }
        parts.add(text.substring(start))
        return parts
    }

    private fun depthDelta(ch: Char): Int = when (ch) {
        '[', '{' -> 1
        ']', '}' -> -1
        else -> 0
    }

    /** Keep the spelling inside each key for comparing paths from the same document. */
    fun dotted(): List<String> = splitTopLevel('.').map { unquoted(it.trim()) }

    private fun unquoted(name: String): String {
        val quote = name.firstOrNull()?.takeIf { it in "\"'" } ?: return name
        return if (name.length > 1 && name.last() == quote) name.substring(1, name.length - 1) else name
    }

    /** Strip quoting and escape markers for clients which address tables by the decoded name. */
    fun decodedPath(): List<String> {
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        val state = TomlQuoteState()
        for (ch in text) {
            val unquoted = state.advance(ch)
            when {
                unquoted && ch == '.' -> {
                    out.add(buf.toString().trim())
                    buf.clear()
                }
                !state.consumedQuote && !state.consumedEscape -> buf.append(ch)
            }
        }
        out.add(buf.toString().trim())
        return out
    }

    fun header(): TomlHeaderMatch? {
        val trimmed = stripComment().trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return null
        val isArray = trimmed.startsWith("[[") && trimmed.endsWith("]]")
        val offset = if (isArray) 2 else 1
        if (trimmed.length <= offset * 2) return null
        val inner = trimmed.substring(offset, trimmed.length - offset).trim()
        return if (inner.isNotEmpty() && validInner(inner)) TomlHeaderMatch(inner, isArray) else null
    }

    private fun validInner(inner: String): Boolean {
        val state = TomlQuoteState()
        for (ch in inner) {
            if (state.advance(ch) && ch in HEADER_FORBIDDEN_CHARS) return false
        }
        return !state.inQuote
    }
}

/** Tracks basic/literal TOML quote state across characters. Returns true when [ch] is outside quotes. */
private class TomlQuoteState {
    private var quote: Char? = null
    private var escaped: Boolean = false
    val inQuote: Boolean get() = quote != null
    var consumedQuote: Boolean = false
        private set
    var consumedEscape: Boolean = false
        private set

    fun advance(ch: Char): Boolean {
        consumedQuote = false
        consumedEscape = false
        return when {
            escaped -> {
                escaped = false
                false
            }
            quote != null -> advanceInsideQuote(ch)
            ch == '"' || ch == '\'' -> {
                quote = ch
                consumedQuote = true
                false
            }
            else -> true
        }
    }

    private fun advanceInsideQuote(ch: Char): Boolean {
        when {
            ch == '\\' && quote == '"' -> {
                escaped = true
                consumedEscape = true
            }
            ch == quote -> {
                quote = null
                consumedQuote = true
            }
        }
        return false
    }
}
