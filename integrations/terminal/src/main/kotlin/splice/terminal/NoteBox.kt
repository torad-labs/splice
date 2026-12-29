// NEW: titled bordered note for the CLI prompt toolkit (cli-wizard CW-2).
package splice.terminal

import splice.core.terminal.CYAN
import splice.core.terminal.RESET

internal class NoteBox(
    private val out: Appendable = System.out,
) {
    fun render(title: String, lines: List<String>) {
        val inner = innerWidth(title, lines)
        val titleFill = inner - TITLE_PREFIX - cells(title)
        paint("$TL$H $title ${H.repeat(titleFill)}$TR")
        for (line in lines) {
            val pad = inner - CONTENT_INDENT - cells(line)
            out.append(CYAN).append(V).append(RESET)
            out.append(' ').append(line).append(" ".repeat(pad))
            out.append(CYAN).append(V).append(RESET).append('\n')
        }
        paint("$BL${H.repeat(inner)}$BR")
    }

    private fun paint(rule: String) {
        out.append(CYAN).append(rule).append(RESET).append('\n')
    }

    private fun innerWidth(title: String, lines: List<String>): Int {
        var widest = 0
        for (line in lines) {
            val w = cells(line)
            if (w > widest) widest = w
        }
        return maxOf(widest + CONTENT_INDENT + 1, cells(title) + TITLE_PREFIX)
    }

    /** How many columns [text] takes: none for a colour or a mark that joins the letter before it, two for a wide
     *  character such as 界, one for any other. */
    private fun cells(text: String): Int {
        val shown = UNSEEN.replace(text, "")
        return shown.codePointCount(0, shown.length) + WIDE.findAll(shown).count()
    }
}

private const val TL = "╭"
private const val TR = "╮"
private const val BL = "╰"
private const val BR = "╯"
private const val H = "─"
private const val V = "│"
private const val TITLE_PREFIX = 3 // dash, space before title, space after title
private const val CONTENT_INDENT = 1
private val UNSEEN = Regex("\u001B\\[[0-9;]*m|[\\p{Mn}\\p{Me}\\p{Cf}]")

// why: the scripts and forms Unicode's EastAsianWidth lists as wide, less the halfwidth ones, and the emoji a terminal
// draws in two columns.
private val WIDE = Regex(
    "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsEmoji_Presentation}" +
        "\\u3000-\\u303E\\uFF01-\\uFF60\\uFFE0-\\uFFE6&&[^\\uFF61-\\uFFDC]]",
)
