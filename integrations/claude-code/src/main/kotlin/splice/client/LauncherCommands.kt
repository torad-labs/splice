// NEW: Dec 29, 2026 — the commands a launcher script runs, read from its text and never run. ClaudeLauncherText looked
// for `claude` anywhere after a space or a quote, so a script that only printed the word was called a launcher. This
// splits the text into commands as a shell does, as far as a launcher needs: words and quotes, comments, separators,
// a name kept in a variable, the words that run the command after them, and the commands inside `$(…)` or after `-c`.
package splice.client

import splice.core.topology.CLAUDE_COMMAND

internal class LauncherCommands(private val script: String) {
    private val separators = setOf(";", "&", "|", "(", ")", "`", "\n")

    // A comment, a separator, or one word: quoted parts, escapes and `${…}` belong to the word they are in.
    private val tokens = Regex(
        """#[^\n]*|[;&|()`\n]|(?:"(?:[^"\\]++|\\[\s\S])*+"|'[^']*+'|\\[\s\S]|\$\{[^}]*+\}|[^\s;&|()`"'\\$]++|\$)++""",
    )
    private val assignment = Regex("""([A-Za-z_][A-Za-z0-9_]*)=([\s\S]*)""")
    private val variable = Regex("""\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?""")
    private val substitution = Regex("""\$\(([^()]*)\)""")
    private val shortOption = Regex("-[A-Za-z]")
    private val duration = Regex("""\d+[smhd]?""")
    private val lookups = setOf("-v", "-V")

    // The shell's own words that a command follows, and the programs that run the command they are given.
    private val runners = setOf(
        "if", "then", "else", "elif", "do", "while", "until", "!", "{", "exec", "command", "eval", "env",
        "nohup", "time", "sudo", "doas", "nice", "ionice", "timeout", "setsid", "stdbuf", "caffeinate", "arch",
        "npx", "bunx", "export",
    )

    /** Each command the script runs: its name as the shell would look it up, then its arguments as written. */
    fun run(): List<List<String>> {
        val commands = split()
        val kept = commands.flatten().mapNotNull { assignment.matchEntire(it) }
            .associate { it.groupValues[1] to bare(it.groupValues[2]) }
        return commands.flatMap(::started).map { listOf(named(it.first(), kept)) + it.drop(1) } +
            commands.flatMap(::nested).flatMap { LauncherCommands(it).run() }
    }

    private fun split(): List<List<String>> {
        val commands = mutableListOf(mutableListOf<String>())
        for (token in tokens.findAll(script.replace("\\\n", " ")).map { it.value }) {
            val words = commands.last()
            when {
                token.startsWith("#") -> Unit
                token !in separators -> words += token
                // `name()` declares a function; it runs nothing.
                token == "(" && words.size == 1 && !words.single().endsWith("$") -> words.clear()
                else -> commands += mutableListOf<String>()
            }
        }
        return commands.filter { it.isNotEmpty() }
    }

    /** What [words] start: the command past every assignment and every word that runs the next one, and the command
     *  after a `--`, where a runner this does not know takes one. `command -v` only looks one up. */
    private fun started(words: List<String>): List<List<String>> {
        if (words.zipWithNext().any { (first, second) -> first == "command" && second in lookups }) return emptyList()
        val at = words.indices.firstOrNull { !passed(words, it) } ?: words.size
        val after = words.indexOf("--").takeIf { it >= 0 }?.let { words.drop(it + 1) }.orEmpty()
        return listOf(words.drop(at), after).filter { it.isNotEmpty() }.distinct()
    }

    /** Whether the word [at] a place still leads to the command: an assignment, a word that runs the next one, or an
     *  option of one with the value it takes. Asked only while every word before it did. */
    private fun passed(words: List<String>, at: Int): Boolean {
        val word = words[at]
        if (assignment.matches(word) || word in runners) return true
        val option = at > 0 && shortOption.matches(words[at - 1])
        return at > 0 && (word.startsWith("-") || duration.matches(word) || (option && !claude(word)))
    }

    private fun claude(word: String): Boolean = bare(word).substringAfterLast('/') == CLAUDE_COMMAND

    /** The scripts inside [words]: each `$(…)` in a quoted word, and the word after a `-c`. */
    private fun nested(words: List<String>): List<String> {
        val substituted = words.filterNot { it.startsWith("'") }.flatMap { word ->
            substitution.findAll(word).map { it.groupValues[1] }
        }
        return substituted + words.zipWithNext().filter { it.first == "-c" }.map { bare(it.second) }
    }

    /** [word] without its quotes, or what [kept] holds for it where it is only a variable. */
    private fun named(word: String, kept: Map<String, String>): String {
        val name = bare(word)
        return variable.matchEntire(name)?.let { kept[it.groupValues[1]] } ?: name
    }

    private fun bare(word: String): String = word.replace("\"", "").replace("'", "")
}
