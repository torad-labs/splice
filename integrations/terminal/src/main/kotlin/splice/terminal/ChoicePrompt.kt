// NEW: the one numbered question splice asks at a terminal, for every verb that offers a person a choice (moved here
// from setup's recovery menus). Off a terminal it prints the same choices and answers null, never blocking on stdin.
package splice.terminal

import splice.core.terminal.TerminalOutput

/** One numbered choice, with what it means in [detail]. */
public data class Choice(val label: String, val detail: String = "")

/** Reads one line from the terminal for a prompt; null on EOF or when no console is attached. */
public fun interface LineReader {
    public operator fun invoke(prompt: String): String?
}

/** The console's own line; null when no controlling console is attached. */
public object ConsoleLineReader : LineReader {
    override fun invoke(prompt: String): String? = System.console()?.readLine(prompt)
}

/** Presents numbered choices on [out] and reads one only when [interactive] is a terminal. */
public class ChoicePrompt(
    private val out: TerminalOutput,
    private val interactive: ConsolePresence,
    private val readLine: LineReader = ConsoleLineReader,
) {
    /** Shows [title] and [options], returning the 0-based choice, or null off a terminal, at the end of input and when
     *  the answer is `q` or no choice on offer. Enter takes [defaultIndex], which a caller sets to a choice that loses
     *  nothing. */
    public fun choose(title: String, options: List<Choice>, defaultIndex: Int = 0): Int? {
        if (title.isNotBlank()) out.line(title)
        options.forEachIndexed { index, option ->
            val suffix = if (option.detail.isBlank()) "" else " (${option.detail})"
            out.line("  [${index + 1}] ${option.label}$suffix")
        }
        val raw = if (interactive()) {
            readLine("Choose [1-${options.size}] (default ${defaultIndex + 1}): ")
        } else {
            null
        }
        return raw?.let { parseChoice(it.trim(), options.size, defaultIndex) }
    }

    private fun parseChoice(text: String, count: Int, defaultIndex: Int): Int? = when {
        text.isEmpty() -> defaultIndex
        text.equals("q", ignoreCase = true) || text.equals("cancel", ignoreCase = true) -> null
        else -> {
            val number = text.toIntOrNull()
            if (number != null && number in 1..count) {
                number - 1
            } else {
                out.line("Invalid selection '$text'; cancelled.")
                null
            }
        }
    }
}
