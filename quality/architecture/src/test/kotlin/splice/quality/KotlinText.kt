// The text-level Kotlin readers the laws share.
//
// They are text-level on purpose: the walls grade what is WRITTEN (a comment above a constant, a literal
// handed to a seam, a `stty` inside a string), which the compiler's model does not carry. One pass,
// [KotlinText.kinds], decides what is code, literal or comment, and every reader is a short pass over its
// verdict. A change to it moves every law's denominator at once.
package splice.quality

import java.io.File

internal object KotlinText {
    /** What a character is to a reader: code, part of a string literal (quotes included), part of a
     *  comment (delimiters included; a line comment stops BEFORE its newline), or part of a character
     *  literal (quotes included). */
    const val CODE: Byte = 0
    const val STRING: Byte = 1
    const val COMMENT: Byte = 2
    const val CHAR: Byte = 3

    private const val RAW_QUOTE = "\"\"\""

    /** Python's `str.splitlines()`: no trailing empty element, and separators beyond `\n`. */
    private val LINE_BOUNDARY = Regex("\r\n|[\n\r\u000B\u000C\u001C-\u001E\u0085  ]")
    private val ENDS_WITH_BOUNDARY = Regex("(?:\r\n|[\n\r\u000B\u000C\u001C-\u001E\u0085  ])$")

    fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val parts = text.split(LINE_BOUNDARY)
        return if (ENDS_WITH_BOUNDARY.containsMatchIn(text)) parts.dropLast(1) else parts
    }

    /** Every `.kt` under `<module dir>/<sourceSet>` of every module the build declares, in path
     *  order — the build-derived denominator the checkers' `<home>/src/main` double-star globs were
     *  standing in for. */
    fun kotlinFiles(map: ProjectMap, sourceSet: String = "src/main"): List<File> =
        map.modules.sorted().flatMap { module ->
            val root = File(map.dir(module), sourceSet)
            if (root.isDirectory) {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
            } else {
                emptyList()
            }
        }

    /** The path a violation names: relative to the repository root, forward slashes. */
    fun rel(map: ProjectMap, file: File): String = file.relativeTo(map.root).invariantSeparatorsPath

    /**
     * One pass from [start]: the kind of every character at or after it (positions before [start]
     * read as code and are never consulted). A quoted string honours backslash escapes, a raw string
     * runs to the last quote of its closing run, and either runs to the end when unterminated.
     * Comments, when [comments] is set, are `//` up to (not including) the newline and `/*` through
     * the `*/` that closes it, nested ones included, unterminated to the end.
     */
    fun kinds(source: String, start: Int = 0, comments: Boolean = true): ByteArray {
        val out = ByteArray(source.length)
        var i = start
        while (i < source.length) {
            val kind = kindAt(source, i, comments)
            val end = endOf(kind, source, i)
            out.fill(kind, i, end)
            i = end
        }
        return out
    }

    /** What opens at [at], an index outside every literal and comment. */
    private fun kindAt(source: String, at: Int, comments: Boolean): Byte = when {
        source[at] == '"' -> STRING
        source[at] == '\'' && charLiteralEnd(source, at) > at + 1 -> CHAR
        comments && source.startsWith("//", at) -> COMMENT
        comments && source.startsWith("/*", at) -> COMMENT
        else -> CODE
    }

    /** The index after the token of [kind] opening at [at]. */
    private fun endOf(kind: Byte, source: String, at: Int): Int = when (kind) {
        STRING -> if (source.startsWith(RAW_QUOTE, at)) rawStringEnd(source, at) else quotedEnd(source, at)
        CHAR -> charLiteralEnd(source, at)
        COMMENT -> if (source.startsWith("//", at)) lineEnd(source, at) else blockCommentEnd(source, at)
        else -> at + 1
    }

    private fun lineEnd(source: String, at: Int): Int =
        source.indexOf('\n', at).let { if (it < 0) source.length else it }

    /** The index after the closer of the block comment opening at [at]; Kotlin nests block comments. */
    private fun blockCommentEnd(source: String, at: Int): Int {
        var depth = 0
        var i = at
        while (i < source.length) {
            val opens = source.startsWith("/*", i)
            val closes = source.startsWith("*/", i)
            if (opens) depth += 1
            if (closes) depth -= 1
            i += if (opens || closes) 2 else 1
            if (depth == 0) return i
        }
        return source.length
    }

    /** The index after the raw string opening at [at]. Of a longer run of quotes, the last three close it. */
    private fun rawStringEnd(source: String, at: Int): Int {
        val close = source.indexOf(RAW_QUOTE, at + RAW_QUOTE.length)
        if (close < 0) return source.length
        var end = close + RAW_QUOTE.length
        while (end < source.length && source[end] == '"') end += 1
        return end
    }

    private fun quotedEnd(source: String, at: Int): Int {
        var i = at + 1
        while (i < source.length && source[i] != '"') i += if (source[i] == '\\') 2 else 1
        return minOf(i + 1, source.length)
    }

    /** The index after the character literal opening at [at], so the quote inside `'"'` opens no string. One that does
     *  not close on its own line is no literal, and only its apostrophe is stepped over. */
    private fun charLiteralEnd(source: String, at: Int): Int {
        val lineEnd = lineEnd(source, at)
        var i = at + 1
        while (i < lineEnd && source[i] != '\'') i += if (source[i] == '\\') 2 else 1
        return if (i < lineEnd) i + 1 else at + 1
    }

    /** Remove line and block comments, respecting string literals (quirks-keys-documented.ts). */
    fun stripComments(source: String): String {
        val kinds = kinds(source)
        return buildString(source.length) {
            source.forEachIndexed { i, ch -> if (kinds[i] != COMMENT) append(ch) }
        }
    }

    /** Replace comment bodies with spaces, preserving length and newlines; literals intact
     *  (env-vars-documented.ts). Length-preserving so every finding's line number is the file's. */
    fun blankComments(source: String): String = blank(source, COMMENT)

    /** Blank comments AND string literals (raw and escaped), preserving offsets and newlines
     *  (autocloseable-closed.ts). Character literals are left as written. */
    fun blankCommentsAndStrings(source: String): String = blank(source, COMMENT, STRING)

    private fun blank(source: String, vararg blanked: Byte): String {
        val kinds = kinds(source)
        return buildString(source.length) {
            source.forEachIndexed { i, ch -> append(if (kinds[i] in blanked && ch != '\n') ' ' else ch) }
        }
    }

    /** +1 on an opening bracket, -1 on a closing one, 0 otherwise; `<>` count only when [angles]
     *  is set (shared-quirks reads generic types; the knob and env readers do not). */
    private fun depthDelta(ch: Char, angles: Boolean): Int = when {
        ch in "({[" -> 1
        ch in ")}]" -> -1
        angles && ch == '<' -> 1
        angles && ch == '>' -> -1
        else -> 0
    }

    /** The balanced pair beginning at or after [start]: the body's first index and the closer's
     *  index, comment- and string-aware (knob-keys-documented.ts `walk`). */
    data class Span(val bodyStart: Int, val closerAt: Int)

    fun balancedSpan(source: String, start: Int, opener: Char, closer: Char): Span? {
        val kinds = kinds(source, start)
        var depth = 0
        var bodyStart = -1
        for (i in start until source.length) {
            if (kinds[i] != CODE) continue
            val ch = source[i]
            if (ch == opener) {
                depth += 1
                if (depth == 1) bodyStart = i + 1
            } else if (ch == closer) {
                depth -= 1
                if (depth == 0 && bodyStart >= 0) return Span(bodyStart, i)
            }
        }
        return null
    }

    /** Split on top-level [separator], dropping comments and respecting strings. Depth counts `({[`
     *  and, when [angles] is set, `<>` too. */
    fun splitTopLevel(body: String, separator: Char = ',', angles: Boolean = false): List<String> {
        val kinds = kinds(body)
        val parts = mutableListOf<String>()
        val buf = StringBuilder()
        var depth = 0
        for (i in body.indices) {
            if (kinds[i] == COMMENT) continue
            val ch = body[i]
            val code = kinds[i] == CODE
            if (code) depth += depthDelta(ch, angles)
            val separates = code && ch == separator
            if (separates && depth == 0) {
                parts += buf.toString()
                buf.setLength(0)
            } else {
                buf.append(ch)
            }
        }
        if (buf.isNotEmpty()) parts += buf.toString()
        return parts
    }

    /** Index of the bracket closing the one at [openIndex], string-aware, over `({[` alike
     *  (env-vars-documented.ts). Comments are NOT skipped here, exactly as there. */
    fun closeParen(text: String, openIndex: Int): Int? {
        val kinds = kinds(text, openIndex, comments = false)
        var depth = 0
        for (i in openIndex until text.length) {
            if (kinds[i] != CODE) continue
            depth += depthDelta(text[i], angles = false)
            if (depth == 0 && text[i] in ")}]") return i
        }
        return null
    }

    fun lineOf(text: String, index: Int): Int = text.substring(0, index).count { it == '\n' } + 1

    /** `# retired: <key> — <reason>` in a surface: (marker present, reason). An empty reason means
     *  the marker is present and the disposition is NOT. */
    fun retiredReason(text: String, key: String): Pair<Boolean, String> {
        val pattern = Regex(
            "^[ \\t]*#[ \\t]*retired:[ \\t]*${Regex.escape(key)}(?![A-Za-z0-9_-])(.*)$",
            RegexOption.MULTILINE,
        )
        val match = pattern.find(text) ?: return false to ""
        return true to match.groupValues[1].trim().replace(Regex("^[—:-]+"), "").trim()
    }

    /** Python's repr for the one value a message embeds, so a failure path reads as it did. */
    fun pyRepr(s: String): String = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

    fun pyReprList(items: List<String>): String = items.joinToString(", ", "[", "]") { pyRepr(it) }
}
