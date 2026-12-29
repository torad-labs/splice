// What each credential write in a source hands over, for CredentialWriteMergesLawTest: the write calls, and whether the
// document each one writes was merged onto the file, followed through local values, private helpers and parameters.
package splice.quality

/** [sources]: repo-relative path -> source text. */
internal class CredentialPayloads(private val sources: Map<String, String>) {
    /** One write call: its line, and the range of the document it hands over. */
    data class Write(val line: Int, val document: IntRange)

    private val scopes = mutableMapOf<String, KotlinScopes>()

    /** Every name that some source declares as each wrapper. */
    private val wrapperNames: Map<String, Set<String>> = Shapes.WRAPPERS.keys.associateWith { type ->
        val declared = Regex("\\b([A-Za-z_]\\w*)\\s*:\\s*$type\\b")
        sources.values.filter { type in it }.flatMap { src -> declared.findAll(src).map { it.groupValues[1] } }.toSet()
    }

    private fun scopesOf(path: String): KotlinScopes = scopes.getOrPut(path) { KotlinScopes(sources.getValue(path)) }

    /** The writes [path] makes through a wrapper, and with [direct] its own atomic writes as well. */
    fun writes(path: String, direct: Boolean): List<Write> {
        val source = sources.getValue(path)
        val wraps = Shapes.WRAPPERS.keys.any { "class $it(" in source }
        return buildList {
            if (direct || wraps) {
                Shapes.DIRECT.findAll(scopesOf(path).code).forEach { match ->
                    add(writeAt(path, match.range.last, "content", 1))
                }
            }
            for ((type, method) in Shapes.WRAPPERS) {
                if (".$method(" in source) addAll(wrapped(path, type, method).map { writeAt(path, it, "document", 0) })
            }
        }
    }

    private fun writeAt(path: String, open: Int, name: String, index: Int): Write {
        val given = argument(path, scopesOf(path).arguments(open), name, index) ?: IntRange.EMPTY
        return Write(KotlinText.lineOf(sources.getValue(path), open), given)
    }

    /** The calls of [method] on a value of [type]: declared so in this file, or not bound here but in another one. */
    private fun wrapped(path: String, type: String, method: String): List<Int> {
        val here = scopesOf(path)
        return Regex("\\b([A-Za-z_]\\w*)\\s*\\.\\s*$method\\s*\\(").findAll(here.code).filter { call ->
            val name = call.groupValues[1]
            val binding = here.resolve(name, call.range.first)
            if (binding == null) name in wrapperNames.getValue(type) else type in binding.types
        }.map { it.range.last }.toList()
    }

    /** Whether the expression at [range] of [path] carries a merged document. */
    fun merged(path: String, range: IntRange, depth: Int = 0): Boolean {
        val here = scopesOf(path)
        if (depth > Shapes.MAX_STEPS) return false
        if (Shapes.MERGE.containsMatchIn(here.text(range))) return true
        return Shapes.NAME.findAll(here.text(range)).any { name ->
            val at = range.first + name.range.first
            if (name.groupValues[2].isEmpty()) {
                mergedValue(path, name.groupValues[1], at, depth)
            } else {
                here.functions.any { it.name == name.groupValues[1] && returnsMerged(path, it, depth) }
            }
        }
    }

    private fun mergedValue(path: String, name: String, at: Int, depth: Int): Boolean {
        val binding = scopesOf(path).resolve(name, at) ?: return false
        val init = binding.init
        return when {
            binding.parameter -> handedMerged(path, name, binding.at, depth)
            init != null -> merged(path, init, depth + 1)
            else -> false
        }
    }

    /** Whether the parameter [name] declared at [at] is given a merged document by every caller. A wrapper's own
     *  parameter is: each call of a wrapper is a write of its own here. */
    private fun handedMerged(path: String, name: String, at: Int, depth: Int): Boolean {
        val function = scopesOf(path).functions.firstOrNull { at in it.signature } ?: return false
        val source = sources.getValue(path)
        if (Shapes.WRAPPERS.any { (type, method) -> method == function.name && "class $type(" in source }) return true
        val index = function.params.indexOf(name)
        val calls = sources.filterValues { "${function.name}(" in it }.keys.flatMap { caller ->
            callsOf(caller, function.name).map { arguments -> caller to argument(caller, arguments, name, index) }
        }
        return calls.isNotEmpty() && calls.all { (caller, given) -> given != null && merged(caller, given, depth + 1) }
    }

    private fun callsOf(path: String, function: String): List<List<IntRange>> {
        val here = scopesOf(path)
        return Regex("(?<!\\bfun )\\b${Regex.escape(function)}\\s*\\(").findAll(here.code)
            .map { here.arguments(it.range.last) }.toList()
    }

    private fun argument(path: String, arguments: List<IntRange>, name: String, index: Int): IntRange? {
        val named = Regex("\\s*$name\\s*=(?!=)")
        for (range in arguments) {
            val label = named.matchAt(scopesOf(path).text(range), 0) ?: continue
            return (range.first + label.value.length)..range.last
        }
        return arguments.getOrNull(index)
    }

    /** Whether everything [function] returns, null aside, is a merged document. */
    private fun returnsMerged(path: String, function: KotlinScopes.Header, depth: Int): Boolean {
        val here = scopesOf(path)
        val returned = Shapes.RETURN.findAll(here.code).map { it.range.last + 1 }
            .filter { it in function.body }.map { it..<here.expressionEnd(it) }
            .ifEmpty { sequenceOf(function.body) }
            .filter { here.text(it).trim() != "null" }.toList()
        return returned.isNotEmpty() && returned.all { merged(path, it, depth + 1) }
    }

    private object Shapes {
        /** The shared primitive, or a provider-local merge built on the same rule (grok, codex, claude). */
        val MERGE = Regex("\\bmerged[A-Za-z]*Json\\s*\\(")
        val DIRECT = Regex("\\bSecureFile\\s*\\.\\s*writeAtomic0600\\s*\\(")
        val NAME = Regex("(?<![\\w.])([A-Za-z_]\\w*)\\s*(\\(?)")
        val RETURN = Regex("\\breturn\\b(?!@)")

        /** The types that write a credential document for their caller, and the method that takes it. */
        val WRAPPERS = mapOf("TokenRenewal" to "persist", "RetainedCredentialWrite" to "write")

        /** A document handed on more often than this is read as not merged. */
        const val MAX_STEPS = 8
    }
}
