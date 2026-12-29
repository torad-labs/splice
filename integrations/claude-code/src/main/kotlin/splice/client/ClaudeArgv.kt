// NEW: V4-257 — a claude argv as splice may log it: every flag, and every value but a prompt's. The
// launch audit line carried the argv whole, so a prompt typed on the command line (a -p query, a
// positional prompt, a system prompt, an agent definition) reached daemon.log and daemon-boot.log.
//
// Which words are prompt text is the CLIENT's grammar, so it is read the way the client reads it:
// commander, as `claude --help` of 2.1.296 declares each option (read 2026-09-26 on 2.1.283: 2.1.282's
// list plus --client-data-url, the only line the two versions' --help differ by; re-read 2026-09-28 on
// 2.1.284, whose --help differs from 2.1.283's only in --model's description text, and 2026-09-29 on
// 2.1.285, whose --help adds --desktop, a switch, and nothing else; re-read 2026-10-01 on
// 2.1.286, whose --help is byte-identical to 2.1.285, and 2.1.287, which removes --client-data-url;
// re-read 2026-10-05 on 2.1.289: its option table is unchanged, and only subcommands differ; re-read
// 2026-10-10 on 2.1.296: the flag set and each flag's argument form match 2.1.289's line for line).
// When V4-256 moves the Claude Code pin, the table is re-read from the new version's --help.
// A switch takes no value, so the bare word after `-p` is the prompt; `<x>` takes the next word;
// `[x]` takes the next word unless it is a flag; `<x...>` takes every following word up to the next
// flag; everything after `--` is positional. A word it cannot place (after a flag the client does not
// list, or a positional) is withheld, never guessed: an unlisted flag fails closed, not open.
//
// Oct 26, 2026 (a relaunch brings a session back as it was): the same grammar reads the words a session was started
// with back into the words that resume it. The relaunch of Oct 26 resumed every session on `-r <id> --model <model>`
// alone, so reviews came back without their agent. A resume keeps every option and drops every prompt, so a session
// never gets its first prompt again, and a word the grammar cannot place stops the relaunch the same way it is withheld.
package splice.client

public object ClaudeArgv {
    /** The options among [args], a person's arguments to Claude Code ([placed]), by name. */
    public fun options(args: List<String>): ClaudeOptions {
        val placed = placed(args)
        // Only plugin paths are kept beside the names, to avoid adding a plugin twice: a value can be a prompt.
        return ClaudeOptions(
            placed.map { it.name },
            placed.filter { it.name == PLUGIN_DIR_FLAG }.mapNotNull { it.value },
        )
    }

    /** Each option among [args] where the client reads it, past the values of the options before it, up to the `--`
     *  that is no option's value (`--system-prompt --` takes it). A cluster gives one option per letter, all at its
     *  word. A word that cannot be placed is passed over alone. */
    public fun placed(args: List<String>): List<PlacedOption> {
        val placed = ArrayList<PlacedOption>()
        var at = 0
        while (at < args.size && args[at] != END_OF_OPTIONS) {
            val next = wordsAt(args, at, emptySet())?.next ?: (at + 1)
            if (isFlag(args[at])) placed += optionsIn(args[at], at, args.subList(at + 1, next))
            at = next
        }
        return placed
    }

    /** The options [word], at [index], names, the last of them taking the words [following] it. */
    private fun optionsIn(word: String, index: Int, following: List<String>): List<PlacedOption> {
        if (word.startsWith(LONG)) {
            val inline = if ('=' in word) word.substringAfter('=') else null
            return listOf(PlacedOption(word.substringBefore('='), index, inline, following))
        }
        val letters = word.drop(1).map { "-$it" }
        val stop = letters.indexOfFirst { OPTIONS[it]?.takes != Takes.NOTHING }
        if (stop < 0) return letters.map { PlacedOption(it, index) }
        val glued = word.substring(stop + 2).ifEmpty { null }
        return letters.take(stop).map { PlacedOption(it, index) } + PlacedOption(letters[stop], index, glued, following)
    }

    /** [argv] with every prompt's text, and every word it cannot place, replaced by its length. The
     *  program (argv[0]), every flag and every listed option's non-prompt value are kept verbatim, so
     *  an argv that carries no prompt comes back unchanged. */
    public fun promptFree(argv: List<String>): List<String> {
        val args = argv.drop(1)
        val shown = args.map(::withheld).toMutableList()
        val options = placed(args)
        val read = options.flatMap { it.index..it.index + it.following.size }.toSet()
        args.indices.firstOrNull { it !in read && args[it] == END_OF_OPTIONS }?.let { shown[it] = args[it] }
        options.forEach { option ->
            shown[option.index] = flag(args[option.index])
            if (OPTIONS[option.name]?.prompt == false) {
                option.following.forEachIndexed { at, word -> shown[option.index + 1 + at] = word }
            }
        }
        return argv.take(1) + shown
    }

    private fun isFlag(word: String): Boolean = word.length > 1 && word.startsWith("-")

    /** A flag as logged: verbatim, but an inline `=value` of a prompt option, or of a flag the client
     *  does not list, is withheld. */
    private fun flag(word: String): String {
        val eq = word.indexOf('=')
        if (!word.startsWith(LONG) || eq < 0) return word
        val spec = OPTIONS[word.substring(0, eq)]
        return if (spec == null || spec.prompt) word.substring(0, eq + 1) + withheld(word.substring(eq + 1)) else word
    }

    private fun withheld(word: String): String = "<${word.length} chars withheld>"

    /** The words that resume [session] from [args], the words its client was started with after the program: every
     *  option kept as given and in order, the prompt and everything after `--` dropped, and whatever picks or starts
     *  another conversation dropped, then `-r` [session] and, when it is known, `--model` [model] in place of the model
     *  it was started with. Null when a word cannot be placed, since it could be the prompt, and when an option misses
     *  the value it needs, since it would take the resume's own words. */
    public fun resumed(args: List<String>, session: String, model: String?): List<String>? {
        val drop = if (model == null) OTHER_SESSION else OTHER_SESSION + MODEL_FLAG
        val kept = ArrayList<String>(args.size)
        var at = 0
        while (at < args.size && args[at] != END_OF_OPTIONS) {
            val read = wordsAt(args, at, drop) ?: return null
            kept += read.words
            at = read.next
        }
        return kept + listOf(RESUME_FLAG, session) + model?.let { listOf(MODEL_FLAG, it) }.orEmpty()
    }

    /** What the client reads at [at]: a bare word, which is prompt text, or an option and its values. */
    private fun wordsAt(args: List<String>, at: Int, drop: Set<String>): Read? = when {
        !isFlag(args[at]) -> Read(emptyList(), at + 1)
        args[at].startsWith(LONG) -> longWords(args, at, drop)
        else -> shortWords(args, at, drop)
    }

    /** The long option at [at] and the values it takes, kept as given or dropped when [drop] names it. Null when the
     *  client does not list it and a bare word follows, which could be its value or the prompt. */
    private fun longWords(args: List<String>, at: Int, drop: Set<String>): Read? {
        val name = args[at].substringBefore('=')
        val takes = OPTIONS[name]?.takes
        val next = if (takes == null || '=' in args[at]) at + 1 else valuesAfter(args, at + 1, takes)
        val unplaced = if (takes == null) bare(args, next) else next > args.size
        return when {
            unplaced -> null
            name in drop -> Read(emptyList(), next)
            else -> Read(args.subList(at, next), next)
        }
    }

    /** The short flag at [at], or a cluster of them, letter by letter: switches, until the first letter that takes a
     *  value ends it, with the rest of the word, or else the words after it, as that value. Each letter comes back as a
     *  flag of its own, a value glued to it as given. */
    private fun shortWords(args: List<String>, at: Int, drop: Set<String>): Read? {
        val word = args[at]
        val letters = word.drop(1).map { "-$it" }
        val stop = letters.indexOfFirst { OPTIONS[it]?.takes != Takes.NOTHING }
        if (stop < 0) return Read(letters - drop, at + 1)
        val letter = letters[stop]
        val takes = OPTIONS[letter]?.takes ?: return unlistedShort(args, at)
        val rest = word.substring(stop + 2)
        val next = if (rest.isEmpty()) valuesAfter(args, at + 1, takes) else at + 1
        val switches = letters.take(stop) - drop
        return when {
            next > args.size -> null
            letter in drop -> Read(switches, next)
            rest.isEmpty() -> Read(switches + letter + args.subList(at + 1, next), next)
            else -> Read(switches + (letter + rest), next)
        }
    }

    /** A short flag the client does not list: alone, it is kept unless a bare word follows that it could take; in a
     *  cluster, the letters after it could be its value, so the word cannot be read. */
    private fun unlistedShort(args: List<String>, at: Int): Read? =
        if (args[at].length > 2 || bare(args, at + 1)) null else Read(listOf(args[at]), at + 1)

    /** The index past the values an option that [takes] them reads from [from] on, the way the client reads them: one
     *  word whatever it is, a word unless it is a flag, or one word and then every word up to the next flag. Past the
     *  end when the option needs a value and none is left. */
    private fun valuesAfter(args: List<String>, from: Int, takes: Takes): Int = when (takes) {
        Takes.NOTHING -> from
        Takes.OPTIONAL -> if (bare(args, from)) from + 1 else from
        Takes.ONE -> from + 1
        Takes.MANY -> {
            var next = from + 1
            while (bare(args, next)) next++
            next
        }
    }

    /** Whether the word at [index] is there and is no flag, so an option before it may take it as a value. */
    private fun bare(args: List<String>, index: Int): Boolean = args.getOrNull(index)?.let { !isFlag(it) } ?: false
}

/** The options of a launch's words by name, in order ([ClaudeArgv.options]): each flag before an inline `=value`. */
public data class ClaudeOptions(val names: List<String>, val pluginDirs: List<String> = emptyList()) {
    /** Whether an option named [name] is among them. */
    public fun has(name: String): Boolean = name in names

    /** Whether they name the model the session starts on: `--model X` or `--model=X` as an option, which outranks
     *  ANTHROPIC_MODEL (#791). A `--model` that is another option's value (`--system-prompt --model`) or follows `--`
     *  is not one. */
    public val namesModel: Boolean get() = has(MODEL_FLAG)
}

/** One option of an argv: its [name] (`--model`, `-r`), the [index] of the word that names it, the value [attached] to
 *  that word (`--model=opus`, `-rID`), and the words [following] it that it takes. */
public data class PlacedOption(
    val name: String,
    val index: Int,
    val attached: String? = null,
    val following: List<String> = emptyList(),
) {
    public val values: List<String> get() = listOfNotNull(attached) + following
    public val value: String? get() = attached ?: following.firstOrNull()
}

/** The words read from one place in an argv, and where the next read starts. */
private data class Read(val words: List<String>, val next: Int)

private const val MODEL_FLAG = "--model"
private const val PLUGIN_DIR_FLAG = "--plugin-dir"
private const val RESUME_FLAG = "-r"

/** What picks or starts another conversation, in every spelling: a resume names its session itself. */
private val OTHER_SESSION = setOf(
    "-c", "--continue", "-r", "--resume", "--session-id", "--fork-session", "-p", "--print", "--from-pr", "--teleport",
    "--cloud", "-w", "--worktree", "--tmux",
)

private enum class Takes { NOTHING, ONE, OPTIONAL, MANY }

private data class OptionSpec(val takes: Takes, val prompt: Boolean = false)

private const val LONG = "--"
private const val END_OF_OPTIONS = "--"

private val SWITCH = OptionSpec(Takes.NOTHING)
private val ONE = OptionSpec(Takes.ONE)
private val OPTIONAL = OptionSpec(Takes.OPTIONAL)
private val MANY = OptionSpec(Takes.MANY)
private val PROMPT_ONE = OptionSpec(Takes.ONE, prompt = true)
private val PROMPT_OPTIONAL = OptionSpec(Takes.OPTIONAL, prompt = true)

/** Every option `claude --help` of 2.1.296 declares, by spelling. The prompt options: --system-prompt
 *  and --append-system-prompt (<prompt>), --agents (its JSON carries each agent's prompt) and --cloud
 *  (a session's description, free text). Removed options fail closed like any other unlisted flag. */
private val OPTIONS: Map<String, OptionSpec> = mapOf(
    "--add-dir" to MANY,
    "--agent" to ONE,
    "--agents" to PROMPT_ONE,
    "--allow-dangerously-skip-permissions" to SWITCH,
    "--allowedTools" to MANY,
    "--allowed-tools" to MANY,
    "--append-system-prompt" to PROMPT_ONE,
    "--autocompact" to ONE,
    "--ax-screen-reader" to SWITCH,
    "--bg" to SWITCH,
    "--background" to SWITCH,
    "--bare" to SWITCH,
    "--betas" to MANY,
    "--brief" to SWITCH,
    "--chrome" to SWITCH,
    "--cloud" to PROMPT_OPTIONAL,
    "-c" to SWITCH,
    "--continue" to SWITCH,
    "--dangerously-skip-permissions" to SWITCH,
    "-d" to OPTIONAL,
    "--debug" to OPTIONAL,
    "--debug-file" to ONE,
    "--desktop" to SWITCH,
    "--disable-slash-commands" to SWITCH,
    "--disallowedTools" to MANY,
    "--disallowed-tools" to MANY,
    "--effort" to ONE,
    "--environment" to ONE,
    "--exclude-dynamic-system-prompt-sections" to SWITCH,
    "--fallback-model" to ONE,
    "--file" to MANY,
    "--fork-session" to SWITCH,
    "--forward-subagent-text" to SWITCH,
    "--from-pr" to OPTIONAL,
    "-h" to SWITCH,
    "--help" to SWITCH,
    "--ide" to SWITCH,
    "--include-hook-events" to SWITCH,
    "--include-partial-messages" to SWITCH,
    "--input-format" to ONE,
    "--json-schema" to ONE,
    "--max-budget-usd" to ONE,
    "--mcp-config" to MANY,
    "--model" to ONE,
    "-n" to ONE,
    "--name" to ONE,
    "--no-chrome" to SWITCH,
    "--no-session-persistence" to SWITCH,
    "--output-format" to ONE,
    "--permission-mode" to ONE,
    "--permission-prompts" to ONE,
    PLUGIN_DIR_FLAG to ONE,
    "--plugin-url" to ONE,
    "-p" to SWITCH,
    "--print" to SWITCH,
    "--prompt-suggestions" to OPTIONAL,
    "--remote-control" to OPTIONAL,
    "--remote-control-session-name-prefix" to ONE,
    "--replay-user-messages" to SWITCH,
    "--restricted" to SWITCH,
    "-r" to OPTIONAL,
    "--resume" to OPTIONAL,
    "--safe-mode" to SWITCH,
    "--session-id" to ONE,
    "--setting-sources" to ONE,
    "--settings" to ONE,
    "--strict-mcp-config" to SWITCH,
    "--system-prompt" to PROMPT_ONE,
    "--system-prompt-snapshot" to ONE,
    "--teleport" to OPTIONAL,
    "--tmux" to SWITCH,
    "--tools" to MANY,
    "--verbose" to SWITCH,
    "-v" to SWITCH,
    "--version" to SWITCH,
    "-w" to OPTIONAL,
    "--worktree" to OPTIONAL,
)
