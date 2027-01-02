// NEW: V4-170 (operator ask 2026-09-19), repaired by V4-172 after two adversarial reviews — the ONE
// place a `strip` layer's matching lives. A strip layer's text is not prompt text: it is a pattern
// list, one regex per non-empty, non-`#` line, and the layer DELETES every paragraph of the client's
// own system text that any pattern matches. Everything else rides through byte-identically:
// unmatched paragraphs, THEIR ORIGINAL SEPARATORS, the client's block order and its cache_control
// breakpoints — so the prompt cache still warms from turn two, which `replace` cannot offer.
//
// A PARAGRAPH IS SEPARATED BY A BLANK LINE, IN WHATEVER LINE ENDING THE TEXT USES (V4-172). The
// first cut of this class split on the literal two-character "\n\n", and `\r\n\r\n` contains no such
// adjacency: CRLF text was ONE paragraph, so a single matching pattern deleted the ENTIRE system
// field. The same literal made a gap of two blank lines leave the next paragraph starting with a
// newline, which silently unhooks every `^`-anchored pattern. Both are why the separators are found
// with a regex and re-emitted VERBATIM rather than normalized: a kept paragraph and the whitespace
// around it reach the wire exactly as the client wrote them.
//
// THE COUNT IS THE SIGNAL, NOT A BOOLEAN (V4-172). "Nothing matched", "some patterns matched" and
// "every paragraph matched" are three different operational states, and a strip layer is configured
// once and then trusted for every turn afterwards — a pattern that goes stale on a Claude Code
// upgrade must not be indistinguishable from one that works. [strip] returns how many paragraphs it
// removed; TurnPrompts stamps it on the turn's perf row.
package splice.core.prompt

import splice.core.util.Cancellables
import splice.core.util.LruSizing
import splice.core.util.SafeFailureText
import java.util.Collections

/** A blank line in any line ending — CR, LF or CRLF — and the WHOLE run of them: a gap of two blank
 *  lines is one separator, so the paragraph after it does not begin with a stray newline that would
 *  unhook every `^`-anchored pattern (V4-172). */
private val PARAGRAPH_BREAK = Regex("\\R(?:[ \\t]*\\R)+")
private val LINE_BREAK = Regex("\\R")
private const val COMMENT = "#"
private const val LINE_PREFIX = "line:"

// why: far more strip layers than a topology configures, so a configured layer stays compiled while the lists a
// person tries in a prompt preview, or edits out of the config, are dropped.
private const val PATTERN_LISTS_KEPT = 64

private data class CompiledStrip(val paragraphs: List<Regex>, val lines: List<Regex>)

/** Compiled pattern lists, keyed by the layer text that declared them, the least recently used going first. A layer
 *  is configured once and read on every turn at every seam, so without this each turn recompiled the whole list on
 *  the request path (V4-172). */
private val COMPILED: MutableMap<String, CompiledStrip> = Collections.synchronizedMap(
    object : LinkedHashMap<String, CompiledStrip>(LruSizing.INITIAL_CAPACITY, LruSizing.LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompiledStrip>?): Boolean =
            size > PATTERN_LISTS_KEPT
    },
)

/** The result of one strip: [text] with [removed] paragraphs or lines gone. When [removed] is 0, [text] is the
 *  SAME INSTANCE that went in, so a seam can leave the wire's bytes untouched by identity. */
public data class Stripped(val text: String, val removed: Int)

/** [text] is a layer's pattern list; [source] names the layer in the load error. Lines prefixed with `line:` delete
 *  only matching lines inside a kept paragraph; every other non-comment line deletes the whole paragraph. */
public class ParagraphStrip(text: String, source: String) {

    private val rules: CompiledStrip = COMPILED.computeIfAbsent(text) { parse(it, source) }

    /** [text] with every paragraph any paragraph pattern matches (a find, not a full match) and every line any
     *  `line:` pattern matches removed, plus the count removed. Kept text and separators are re-emitted verbatim. */
    public fun strip(text: String): Stripped {
        val breaks = PARAGRAPH_BREAK.findAll(text).toList()
        if (breaks.isEmpty()) return oneParagraph(text)
        val kept = StringBuilder()
        var removed = 0
        var pending: String? = null
        var start = 0
        for (edge in breaks) {
            val step = keep(kept, text.substring(start, edge.range.first), pending, edge.value)
            removed += step.removed
            pending = step.next ?: pending
            start = edge.range.last + 1
        }
        removed += keep(kept, text.substring(start), pending, "").removed
        return if (removed == 0) Stripped(text, 0) else Stripped(kept.toString(), removed)
    }

    /** Appends [paragraph] (or its surviving lines) to [kept] behind [pending], returning the separator to hold for
     *  the next paragraph (null when the whole paragraph went) and how many items were removed. */
    private fun keep(kept: StringBuilder, paragraph: String, pending: String?, next: String): KeepStep {
        if (rules.paragraphs.any { it.containsMatchIn(paragraph) }) return KeepStep(null, 1)
        val after = stripLines(paragraph)
        if (after.removed > 0 && after.text.isEmpty()) return KeepStep(null, after.removed)
        kept.append(pending.orEmpty()).append(after.text)
        return KeepStep(next, after.removed)
    }

    private fun oneParagraph(text: String): Stripped {
        if (rules.paragraphs.any { it.containsMatchIn(text) }) return Stripped("", 1)
        val after = stripLines(text)
        return if (after.removed == 0) Stripped(text, 0) else after
    }

    private fun stripLines(paragraph: String): Stripped {
        if (rules.lines.isEmpty()) return Stripped(paragraph, 0)
        val breaks = LINE_BREAK.findAll(paragraph).toList()
        if (breaks.isEmpty()) {
            return if (rules.lines.any { it.containsMatchIn(paragraph) }) Stripped("", 1) else Stripped(paragraph, 0)
        }
        val kept = StringBuilder()
        var removed = 0
        var pending: String? = null
        var start = 0
        for (edge in breaks) {
            val line = paragraph.substring(start, edge.range.first)
            if (rules.lines.any { it.containsMatchIn(line) }) {
                removed += 1
            } else {
                kept.append(pending.orEmpty()).append(line)
                pending = edge.value
            }
            start = edge.range.last + 1
        }
        val tail = paragraph.substring(start)
        if (rules.lines.any { it.containsMatchIn(tail) }) {
            removed += 1
        } else {
            kept.append(pending.orEmpty()).append(tail)
        }
        return if (removed == 0) Stripped(paragraph, 0) else Stripped(kept.toString(), removed)
    }

    private fun parse(text: String, source: String): CompiledStrip {
        val entries = text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith(COMMENT) }
        require(entries.isNotEmpty()) { "$source strip layer names no pattern: every line is blank or a # comment" }
        val paragraphs = mutableListOf<Regex>()
        val lines = mutableListOf<Regex>()
        for (entry in entries) {
            if (entry.startsWith(LINE_PREFIX)) {
                val body = entry.removePrefix(LINE_PREFIX).trim()
                require(body.isNotEmpty()) { "$source strip pattern is not a regex: `$entry` (empty line pattern)" }
                lines += compile(body, entry, source)
            } else {
                paragraphs += compile(entry, entry, source)
            }
        }
        return CompiledStrip(paragraphs, lines)
    }

    private fun compile(pattern: String, raw: String, source: String): Regex =
        Cancellables.runCatchingCancellable { Regex(pattern) }.getOrElse { failure ->
            throw IllegalArgumentException(
                "$source strip pattern is not a regex: `$raw` (${SafeFailureText.render(failure)})",
                failure,
            )
        }
}

private data class KeepStep(val next: String?, val removed: Int)
