// NEW: CW-4 — multi-choice picker. Rewinds exactly the lines it drew so scrollback holds one
// final state; Space toggles, Enter below minimum repaints a dim reason and keeps reading.
package splice.terminal

import splice.core.terminal.BOLD
import splice.core.terminal.CYAN
import splice.core.terminal.DIM
import splice.core.terminal.GREEN
import splice.core.terminal.RESET

/** One menu row: the [value] a choice returns, the [label] drawn, and an optional dim [hint]. */
public data class SelectOption<T>(
    public val value: T,
    public val label: String,
    public val hint: String? = null,
)

/** What a multi-choice picker ended with: the values in option order, or Escape / Ctrl-C. */
public sealed class MultiSelectOutcome<out T> {
    public data class Chosen<T>(public val values: List<T>) : MultiSelectOutcome<T>()
    public data object Cancelled : MultiSelectOutcome<Nothing>()
}

/** A multi-choice picker; with no console it is the initial selection, drawn nowhere. */
public class MultiSelectPrompt(
    private val keys: KeyReader,
    private val terminal: TerminalMode,
    private val out: Appendable,
    private val hasConsole: ConsolePresence = ConsolePresence { System.console() != null },
) {
    public fun <T> ask(
        question: String,
        options: List<SelectOption<T>>,
        initiallySelected: Set<T>,
        minimum: Int,
    ): MultiSelectOutcome<T> {
        val offered = options.map { it.value }.filterTo(mutableSetOf()) { it in initiallySelected }
        // With no console nothing can be ticked, and with no row there is nothing to tick.
        if (!hasConsole() || options.isEmpty()) {
            return confirm(offered, options, minimum) ?: MultiSelectOutcome.Cancelled
        }
        return terminal.raw { runMenu(question, options, offered, minimum) }
    }

    private fun <T> runMenu(
        question: String,
        options: List<SelectOption<T>>,
        selected: MutableSet<T>,
        minimum: Int,
    ): MultiSelectOutcome<T> {
        var cursor = 0
        var painted = 0
        var notice: String? = null
        var outcome: MultiSelectOutcome<T> = MultiSelectOutcome.Cancelled
        var done = false
        while (!done) {
            if (painted > 0) rewind(painted)
            painted = paint(question, options, cursor, selected, notice)
            val key = keys.read()
            cursor = wrapCursor(cursor, options.lastIndex, key)
            when (key) {
                Key.Space -> notice = toggle(selected, options[cursor].value, minimum, notice)
                Key.Enter -> {
                    val confirmed = confirm(selected, options, minimum)
                    if (confirmed == null) {
                        notice = "select at least $minimum"
                    } else {
                        outcome = confirmed
                        done = true
                    }
                }
                Key.Escape, Key.CtrlC -> {
                    outcome = MultiSelectOutcome.Cancelled
                    done = true
                }
                Key.Up, Key.Down, Key.Left, Key.Right, Key.Backspace, is Key.Char -> Unit
            }
        }
        // The answered list stays on the screen without its line of keys.
        rewind(1)
        return outcome
    }

    private fun wrapCursor(cursor: Int, last: Int, key: Key): Int = when (key) {
        Key.Up -> if (cursor == 0) last else cursor - 1
        Key.Down -> if (cursor == last) 0 else cursor + 1
        Key.Space, Key.Enter, Key.Escape, Key.CtrlC, Key.Left, Key.Right, Key.Backspace, is Key.Char -> cursor
    }

    private fun <T> toggle(
        selected: MutableSet<T>,
        value: T,
        minimum: Int,
        notice: String?,
    ): String? {
        if (value in selected) selected.remove(value) else selected.add(value)
        return if (selected.size >= minimum) null else notice
    }

    private fun <T> confirm(
        selected: Set<T>,
        options: List<SelectOption<T>>,
        minimum: Int,
    ): MultiSelectOutcome<T>? {
        if (selected.size < minimum) return null
        return MultiSelectOutcome.Chosen(options.filter { it.value in selected }.map { it.value })
    }

    private fun <T> paint(
        question: String,
        options: List<SelectOption<T>>,
        cursor: Int,
        selected: Set<T>,
        notice: String?,
    ): Int {
        out.append(BOLD).append(question).append(RESET).append('\n')
        for (i in options.indices) {
            paintRow(options[i], active = i == cursor, on = options[i].value in selected)
        }
        // The keys, under the rows; a notice (why Enter was refused) takes the line while it stands. A tick list
        // named no key until Nov 11, 2026, and a person at a column of empty circles pressed Enter, which ticks
        // nothing.
        out.append(DIM).append(notice ?: KEYS).append(RESET).append('\n')
        return options.size + 2
    }

    private fun <T> paintRow(option: SelectOption<T>, active: Boolean, on: Boolean) {
        if (active) {
            out.append(CYAN).append(POINTER).append(RESET).append(' ')
        } else {
            out.append(INACTIVE_PAD)
        }
        if (on) {
            out.append(GREEN).append(CHECKED).append(RESET)
        } else {
            out.append(DIM).append(UNCHECKED).append(RESET)
        }
        if (active) {
            out.append(' ').append(option.label)
        } else {
            out.append(' ').append(DIM).append(option.label).append(RESET)
        }
        val hint = option.hint
        if (hint != null) {
            out.append(HINT_GAP).append(DIM).append(hint).append(RESET)
        }
        out.append('\n')
    }

    private fun rewind(lines: Int) {
        repeat(lines) {
            out.append(CSI_CUU).append(CSI_EL)
        }
    }
}

private const val KEYS = "space ticks a row · enter continues"
private const val POINTER = "❯"
private const val CHECKED = "◉"
private const val UNCHECKED = "○"
private const val INACTIVE_PAD = "  "
private const val HINT_GAP = "  "
private const val CSI_CUU = "\u001B[A"
private const val CSI_EL = "\u001B[2K"
