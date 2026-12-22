// NEW: reusable numbered interactive recovery menus for setup, desktop and side-by-side flows.
// Non-TTY runs print the same structured options and return null without ever blocking on stdin.
package splice.setup.wizard

import splice.core.terminal.TerminalOutput
import splice.sessions.command.hook.StreamTerminal

/** One numbered choice in an interactive recovery or setup menu. */
internal data class RecoveryOption(
    public val label: String,
    public val detail: String = "",
)

/** Reads one line from the terminal for a prompt; null on EOF or when no console is attached. */
internal fun interface LineReader {
    public operator fun invoke(prompt: String): String?
}

/** Default console line reader; returns null when no controlling console is attached. */
internal object ConsoleLineReader : LineReader {
    override fun invoke(prompt: String): String? = System.console()?.readLine(prompt)
}

/** Presents numbered options on [out] and reads a choice only when [interactive] is a terminal. */
internal class SetupRecovery(
    private val out: TerminalOutput,
    private val interactive: StreamTerminal,
    private val readLine: LineReader = ConsoleLineReader,
) {
    /** Shows [title] and [options], returning the 0-based chosen index on a terminal or null when non-TTY/cancelled. */
    public fun choose(title: String, options: List<RecoveryOption>, defaultIndex: Int = 0): Int? {
        if (options.isEmpty()) return null
        if (title.isNotBlank()) out.line(title)
        options.forEachIndexed { index, option ->
            val suffix = if (option.detail.isBlank()) "" else " (${option.detail})"
            out.line("  [${index + 1}] ${option.label}$suffix")
        }
        val safeDefault = defaultIndex.coerceIn(options.indices)
        val raw = if (interactive.isTerminal()) {
            readLine("Choose [1-${options.size}] (default ${safeDefault + 1}): ")
        } else {
            null
        }
        return raw?.let { parseChoice(it.trim(), options.size, safeDefault) }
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
