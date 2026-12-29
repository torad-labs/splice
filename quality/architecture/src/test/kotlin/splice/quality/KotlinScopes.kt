// Which declaration a name in a Kotlin source refers to, read from the text: the brackets paired, the functions and
// classes with their parameters and bodies, and each binding of a name with the scope it holds in. A law that matched a
// name anywhere in a file took one function's `lock` for another's; it asks here which `lock` is meant.
//
// Read from the text on purpose, like KotlinText: a law here grades fixtures that do not compile as well as the tree. A
// type the text does not spell (an inferred initializer) is unknown, and each law says what it does with an unknown.
package splice.quality

internal class KotlinScopes(private val source: String) {
    /** [source] with comments, literals and backticked names blanked; every offset still names the same character. */
    val code: String = blanked(source)

    /** The other bracket of the pair at each offset, or -1. */
    private val partner = IntArray(code.length) { -1 }

    /** The innermost bracket open before each offset, or -1. */
    private val opener = IntArray(code.length) { -1 }

    /** One function. [signature] spans what its parentheses hold; [body] is empty when it has none. */
    data class Header(
        val name: String,
        val at: Int,
        val signature: IntRange,
        val params: List<String>,
        val annotations: String,
        val body: IntRange,
    )

    /** One binding of a name: the offsets it holds in, the types its declaration spells, the types their type
     *  arguments name (`Lease` in `Map<String, Lease>`), and its initializer (of a parameter, its default). */
    data class Binding(
        val at: Int,
        val scope: IntRange,
        val types: Set<String>,
        val held: Set<String>,
        val init: IntRange?,
        val property: Boolean,
        val parameter: Boolean,
    )

    private val bound = mutableMapOf<String, List<Binding>>()

    init {
        val open = ArrayDeque<Int>()
        for (i in code.indices) {
            opener[i] = open.lastOrNull() ?: -1
            if (code[i] in Shapes.OPENERS) open.addLast(i)
            val kind = Shapes.CLOSERS.indexOf(code[i])
            // A bracket left over from a string template closes with whatever is around it.
            val depth = if (kind < 0) -1 else open.indexOfLast { code[it] == Shapes.OPENERS[kind] }
            if (depth >= 0) {
                partner[open[depth]] = i
                partner[i] = open[depth]
                while (open.size > depth) open.removeLast()
            }
        }
    }

    val functions: List<Header> by lazy {
        // A backticked name is blank in [code], so it is read where it was written.
        Shapes.FUNCTION.findAll(code).map { header(it, source.substring(it.groups[1]!!.range).trim('`')) }.toList()
    }

    /** The innermost function whose body covers [at]. */
    fun functionAt(at: Int): Header? = functions.filter { at in it.body }.maxByOrNull { it.at }

    fun text(range: IntRange): String = code.substring(range)

    /** The bracket that opens the innermost pair around [at], or -1 at the top level. */
    fun openerOf(at: Int): Int = opener[at]

    /** The name an expression ends with, where it is written, whether it is called there, and where the block it is
     *  given ends (`run { … }`, `finally { … }`), or -1. */
    data class Operand(val name: String, val at: Int, val call: Boolean, val blockEnd: Int)

    /** The last name of the expression that ends before [end]: `c` in `a.b.c`, `a.c(x)` and `a.c { … }`. */
    fun operandBefore(end: Int): Operand? {
        val last = lastBefore(end) { !it.isWhitespace() && it !in "?!" }
        var name = last
        // A call's parentheses, its trailing lambda, or both.
        for (bracket in "})") if (code.getOrNull(name) == bracket) name = solidBefore(partner[name])
        val first = lastBefore(name + 1) { !it.isLetterOrDigit() && it != '_' }
        if (first == name) return null
        val blockEnd = if (code[last] == '}') last else -1
        return Operand(code.substring(first + 1, name + 1), first + 1, name != last, blockEnd)
    }

    /** The dot that joins the name at [at] to its owner, or -1 when it stands alone. */
    fun dotBefore(at: Int): Int = solidBefore(at).takeIf { it >= 0 && code[it] == '.' } ?: -1

    private fun solidBefore(end: Int): Int = lastBefore(end) { !it.isWhitespace() }

    private inline fun lastBefore(end: Int, wanted: (Char) -> Boolean): Int {
        var i = end - 1
        while (i >= 0 && !wanted(code[i])) i -= 1
        return i
    }

    /** The class, interface or object whose constructor or body declares the member at [at]. */
    fun typeDeclaring(at: Int): String? {
        val open = opener[at]
        if (open < 0) return null
        return Shapes.TYPE.findAll(code).lastOrNull { it.range.first < open && opener[it.range.first] == opener[open] }
            ?.groupValues?.get(1)
    }

    /** The arguments of the call whose parenthesis opens at [open], as ranges of [code]. */
    fun arguments(open: Int): List<IntRange> {
        val end = closer(open)
        val out = mutableListOf<IntRange>()
        var from = open + 1
        var i = from
        while (i < end) {
            if (code[i] == ',') {
                out += from..<i
                from = i + 1
            }
            i = if (code[i] in Shapes.OPENERS) closer(i) + 1 else i + 1
        }
        out += from..<end
        // Nothing stands after a trailing comma; a string is blank in [code] and is an argument.
        return out.filter { text(it).isNotBlank() || '"' in source.substring(it) }
    }

    /** The binding of [name] that a use at [at] refers to, or null when this file binds none there. In
     *  `val path = path.normalize()` the second name is the outer one. */
    fun resolve(name: String, at: Int): Binding? =
        bindings(name).filter { at in it.scope && (it.init == null || at !in it.init) }
            .maxWithOrNull(compareBy({ it.scope.first }, { it.at }))

    /** Every binding of [name] in the file: a declared type, an initializer, a lambda or loop variable. */
    fun bindings(name: String): List<Binding> = bound.getOrPut(name) {
        val declaration = Regex(
            "(?<![\\w.@:])(?:(val|var)\\s+)?$name\\s*:(?!:)\\s*([\\w.]*)(${Shapes.TYPE_ARGUMENTS})?",
        )
        val typed = declaration.findAll(code).map { m ->
            val init = Shapes.TYPE_TO_INITIALIZER.matchAt(code, m.range.last + 1)
                ?.let { it.range.last + 1..<expressionEnd(it.range.last + 1) }
            val (keyword, type, arguments) = m.destructured
            val declared = type.substringAfterLast('.').ifEmpty { null }
            val types = setOfNotNull(declared, init?.let(::constructed))
            val held = typeNames(arguments) + argumentTypes(init)
            binding(m.range.first, types, held, init, property = keyword.isNotEmpty())
        }
        val inferred = Regex("\\b(?:val|var)\\s+$name\\s*(?:=|by\\b)").findAll(code).map { m ->
            val init = m.range.last + 1..<expressionEnd(m.range.last + 1)
            binding(m.range.first, setOfNotNull(constructed(init)), argumentTypes(init), init, property = true)
        }
        val untyped = Regex(
            "\\{\\s*(?:\\w+\\s*,\\s*)*(?=$name\\s*(?:,\\s*\\w+\\s*)*->)|\\bfor\\s*\\(\\s*(?=$name\\s+in\\b)|" +
                "\\bval\\s*(?=\\([^)=]*\\b$name\\b[^)=]*\\)\\s*=)",
        ).findAll(code).map { m -> binding(m.range.last + 1, emptySet(), emptySet(), null, property = false) }
        (typed + inferred + untyped).toList()
    }

    /** The type [init] constructs, when the construction is the whole of it. */
    private fun constructed(init: IntRange): String? {
        val call = Shapes.CONSTRUCTED.matchAt(code, init.first) ?: return null
        val rest = text(minOf(closer(call.range.last), init.last) + 1..init.last)
        return call.groupValues[1].takeIf { Shapes.STILL_THAT_VALUE.matchesAt(rest, 0) }
    }

    /** The type arguments of the call [init] starts with: `Lease` in `mutableListOf<Lease>()`. */
    private fun argumentTypes(init: IntRange?): Set<String> =
        typeNames(init?.let { Shapes.GENERIC_CALL.matchAt(code, it.first) }?.groupValues?.get(1).orEmpty())

    private fun typeNames(arguments: String): Set<String> =
        Shapes.TYPE_NAME.findAll(arguments).map { it.value }.toSet()

    private fun binding(
        at: Int,
        types: Set<String>,
        held: Set<String>,
        init: IntRange?,
        property: Boolean,
    ): Binding {
        val open = opener[at]
        val parenthesized = open >= 0 && code[open] == '('
        val scope = when {
            open < 0 -> code.indices
            parenthesized -> open..(bodyAfter(closer(open) + 1)?.last ?: closer(open))
            else -> open + 1..<closer(open)
        }
        return Binding(at, scope, types, held, init, property, parenthesized)
    }

    private fun header(match: MatchResult, name: String): Header {
        val open = match.range.last
        val signature = open + 1..<closer(open)
        val params = ConstructorWidth.splitParams(text(signature))
            .map { Shapes.PARAMETER.find(it)?.groupValues?.get(1).orEmpty() }
        val at = match.range.first
        val above = code.substring(maxOf(0, at - Shapes.ANNOTATIONS_SPAN), at)
        val annotations = Shapes.ANNOTATIONS.find(above)?.value.orEmpty()
        return Header(name, at, signature, params, annotations, bodyAfter(closer(open) + 1) ?: IntRange.EMPTY)
    }

    /** The body that follows a parameter list ending before [after]: braces, or the expression after `=`. */
    private fun bodyAfter(after: Int): IntRange? {
        var i = after
        while (i < code.length) {
            when (code[i]) {
                '(', '[' -> i = closer(i) + 1
                '{' -> return i + 1..<closer(i)
                '=' -> return i + 1..<expressionEnd(i + 1)
                ')', ']', '}' -> return null
                '\n' -> if (joined(i, Shapes.SIGNATURE_GOES_ON)) i += 1 else return null
                else -> i += 1
            }
        }
        return null
    }

    /** Where the expression starting at [from] ends: a comma, a closing bracket, or a line that nothing continues. */
    fun expressionEnd(from: Int): Int {
        var i = from
        while (i < code.length && code[i].isWhitespace()) i += 1
        while (i < code.length) {
            val ch = code[i]
            val lineEnds = ch == '\n' && !joined(i, Shapes.EXPRESSION_GOES_ON)
            if (lineEnds || ch in Shapes.EXPRESSION_ENDS) return i
            i = if (ch in Shapes.OPENERS) closer(i) + 1 else i + 1
        }
        return code.length
    }

    /** Where the default of an elvis in [range] begins, or the end of [range]. */
    fun elvis(range: IntRange): Int {
        var i = range.first
        while (i <= range.last) {
            if (code.startsWith("?:", i)) return i
            i = if (code[i] in Shapes.OPENERS) closer(i) + 1 else i + 1
        }
        return range.last + 1
    }

    /** Whether the line break at [newline] is inside one expression or signature. */
    private fun joined(newline: Int, next: Regex): Boolean {
        var before = newline
        while (before > 0 && code[before].isWhitespace()) before -= 1
        return code[before] in Shapes.UNFINISHED || next.matchesAt(code, newline)
    }

    private fun closer(open: Int): Int = if (partner[open] < 0) code.length else partner[open]

    private fun blanked(source: String): String {
        val text = KotlinText.blankCommentsAndStrings(source)
        return Shapes.QUOTED_NAME_OR_CHAR.replace(text) { quoted ->
            val quote = quoted.value.take(1)
            quote + " ".repeat(quoted.value.length - 2) + quote
        }
    }

    private object Shapes {
        const val OPENERS = "([{"
        const val CLOSERS = ")]}"
        const val EXPRESSION_ENDS = "$CLOSERS,;"

        /** How far above a function its annotations are looked for. */
        const val ANNOTATIONS_SPAN = 400

        /** What a line ends with when the next one belongs to it. */
        const val UNFINISHED = "=+-*/%&|<,(:?."
        const val TYPE_ARGUMENTS = "<[\\w\\s.<>?,*]*>"
        val GENERIC_CALL = Regex("\\s*[\\w.]+($TYPE_ARGUMENTS)\\s*[({]")
        val TYPE_NAME = Regex("\\b[A-Z]\\w*")
        val EXPRESSION_GOES_ON = Regex("\\s*(?:\\.|\\?|&&|\\|\\||else\\b)")
        val SIGNATURE_GOES_ON = Regex("\\s*[:{=,]")
        val QUOTED_NAME_OR_CHAR = Regex("`[^`\\n]+`|'(?:\\\\[^\\n][^'\\n]*|[^'\\\\\\n])'")
        val FUNCTION = Regex("\\bfun\\s+(?:<[^(){}]*?>\\s*)?(?:[\\w.<>?, *]+\\.)?([A-Za-z_]\\w*|`[^`\\n]*`)\\s*\\(")
        val TYPE = Regex("\\b(?:class|interface|object)\\s+([A-Za-z_]\\w*)")
        val PARAMETER = Regex("(?:^|\\s)([A-Za-z_]\\w*)\\s*:(?!:)")
        val ANNOTATIONS = Regex(
            "(?:@[A-Za-z][\\w.]*(?:\\([^()]*\\))?\\s+)+" +
                "(?:(?:public|internal|private|protected|suspend|override|open)\\s+)*$",
        )
        val STILL_THAT_VALUE = Regex("\\s*(?:\\.\\s*(?:also|apply)\\b|$)")
        val CONSTRUCTED = Regex("\\s*(?:[A-Za-z_]\\w*\\s*\\.\\s*)*([A-Z]\\w*)\\s*\\(")
        val TYPE_TO_INITIALIZER = Regex("[^=,\\n(){}]*=")
    }
}
