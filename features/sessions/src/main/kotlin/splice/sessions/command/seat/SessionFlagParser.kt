// NEW: strict flag parser for `splice session` subcommands.
package splice.sessions.command.seat

/** Strict flag parser for `splice session` subcommands. Returns null on unknown, empty, or duplicate flags. */
internal class SessionFlagParser(
    private val valued: Set<String>,
    private val switches: Set<String>,
) {
    data class Parsed(
        val words: List<String>,
        val values: Map<String, String>,
        val switches: Set<String>,
    )

    fun parse(args: List<String>): Parsed? {
        val words = mutableListOf<String>()
        val values = linkedMapOf<String, String>()
        val active = linkedSetOf<String>()
        var index = 0
        while (index < args.size) {
            val step = consume(args, index, words, values, active) ?: return null
            index += step
        }
        return Parsed(words, values, active)
    }

    private fun consume(
        args: List<String>,
        index: Int,
        words: MutableList<String>,
        values: MutableMap<String, String>,
        active: MutableSet<String>,
    ): Int? {
        val token = args[index]
        return when {
            token in switches -> takeSwitch(token, active)
            token in valued -> takeValued(token, args.getOrNull(index + 1), values, step = 2)
            token.startsWith("-") -> takeInlineValued(token, values)
            else -> {
                words += token
                1
            }
        }
    }

    private fun takeSwitch(token: String, active: MutableSet<String>): Int? =
        if (active.add(token)) 1 else null

    private fun takeInlineValued(token: String, values: MutableMap<String, String>): Int? {
        val eq = token.indexOf('=')
        if (eq <= 0) return null
        val flag = token.substring(0, eq)
        return if (flag in valued) takeValued(flag, token.substring(eq + 1), values, step = 1) else null
    }

    private fun takeValued(flag: String, value: String?, values: MutableMap<String, String>, step: Int): Int? {
        if (value.isNullOrBlank() || flag in values) return null
        values[flag] = value
        return step
    }
}
