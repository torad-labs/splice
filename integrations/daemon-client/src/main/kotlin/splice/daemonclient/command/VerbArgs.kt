// How a control-plane verb reads its argv: positionals, flags that take a value, and switches that stand alone.
package splice.daemonclient.command

// why: every verb that answers from the daemon takes it, to print that answer as one line of JSON instead of text.
public const val JSON_SWITCH: String = "--json"

/** The word after which nothing is a flag. */
public const val END_OF_FLAGS: String = "--"

/** One verb's words: the positionals in order, the flags that take a value, and the switches that stand alone. */
public data class VerbArgs(
    public val words: List<String>,
    public val values: Map<String, String>,
    public val switches: Set<String>,
)

/** Splits argv into [VerbArgs] against the flags a verb accepts; null on an unknown, repeated or valueless flag. */
public class VerbArgsParser(private val valued: Set<String>, private val standalone: Set<String>) {
    public fun parse(args: List<String>): VerbArgs? {
        val words = mutableListOf<String>()
        val values = mutableMapOf<String, String>()
        val switches = mutableSetOf<String>()
        var i = 0
        while (i < args.size) {
            val word = args[i]
            // How many words this one took: a valued flag takes the next word too; null is an unknown or repeated flag.
            val took = when {
                word in valued -> args.getOrNull(i + 1)?.takeIf { values.put(word, it) == null }?.let { 2 }
                word in standalone -> 1.takeIf { switches.add(word) }
                word.startsWith("--") -> null
                else -> 1.takeIf { words.add(word) }
            }
            i += took ?: return null
        }
        return VerbArgs(words, values, switches)
    }
}
