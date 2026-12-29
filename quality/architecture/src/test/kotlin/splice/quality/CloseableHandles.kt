// Which closeable types some production handle is closed as, for AutoCloseableClosedLawTest. Each `name.close()`,
// `name.use { }` and `name::close` is read where it stands, and `name` resolved to the binding it refers to there.
package splice.quality

/** [sources]: path -> comment-and-string-blanked text. [closeable]: every type of [decls] that is one. */
internal class CloseableHandles(
    private val sources: Map<String, String>,
    decls: List<AutoCloseableClosed.Decl>,
    private val closeable: Set<String>,
) {
    /** The types a value may have, and those it may hold when it is a collection, a `Result` or a reference. */
    private data class Types(val self: Set<String> = emptySet(), val held: Set<String> = emptySet()) {
        /** One of the values it holds, which may hold others in turn: a `Map<Path, Result<Reader>>` names them all. */
        val inside: Types get() = Types(held, held)

        operator fun plus(other: Types) = Types(self + other.self, held + other.held)
    }

    private val scopes = mutableMapOf<String, KotlinScopes>()
    private val declared: Set<String> = decls.map { it.name }.toSet()
    private val supers: Map<String, List<String>> =
        decls.associate { d -> d.name to d.supers.map { it.substringAfterLast('.') } }

    /** Function name -> the closeable types that functions of that name say they return. */
    private val returned: Map<String, Set<String>> = sources.flatMap { (path, src) ->
        Shapes.RETURNS.findAll(src).filter { it.groupValues[1] in closeable }.mapNotNull { m ->
            scopesOf(path).functions.firstOrNull { it.signature.last + 1 == m.range.first }?.name?.to(m.groupValues[1])
        }
    }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.toSet() }

    fun closed(): Set<String> = sources.flatMap { (path, src) ->
        Shapes.CLOSING.findAll(src).flatMap { typesBefore(scopesOf(path), it.range.first).self }
    }.toSet()

    private fun scopesOf(path: String): KotlinScopes = scopes.getOrPut(path) { KotlinScopes(sources.getValue(path)) }

    /** The types of the expression ending before [end], as far as the text spells them. */
    private fun typesBefore(here: KotlinScopes, end: Int, renames: Int = 0): Types {
        val operand = here.operandBefore(end)
        if (operand == null || renames > Shapes.MAX_RENAMES) return Types()
        val dot = here.dotBefore(operand.at)
        val owner = if (dot < 0) null else here.operandBefore(dot)
        return when {
            owner != null && operand.name in Shapes.HELD_VALUE ->
                typesBefore(here, dot, renames + 1).inside +
                    if (operand.call) made(operand, owner) else named(here, operand, owner, renames)
            operand.call -> answered(here, operand, owner, renames)
            else -> named(here, operand, owner, renames)
        }
    }

    /** What the call [operand] on [owner] answers. `try { … } finally { … }` answers what its first block does, and a
     *  block the last expression in it. */
    private fun answered(
        here: KotlinScopes,
        operand: KotlinScopes.Operand,
        owner: KotlinScopes.Operand?,
        renames: Int,
    ): Types = when (operand.name) {
        in Shapes.SAME_VALUE -> typesBefore(here, here.dotBefore(operand.at), renames + 1)
        in Shapes.AFTER_VALUE -> typesBefore(here, operand.at, renames + 1)
        in Shapes.BLOCK_VALUE -> typesBefore(here, operand.blockEnd, renames + 1)
        else -> made(operand, owner)
    }

    /** What [operand] names: the type itself in `Lease::close`, its binding in this file, else the properties of that
     *  name. */
    private fun named(
        here: KotlinScopes,
        operand: KotlinScopes.Operand,
        owner: KotlinScopes.Operand?,
        renames: Int,
    ): Types {
        if (operand.name in declared) return Types(setOf(operand.name))
        if (operand.name == "it") return lambdaValue(here, operand.at, renames)
        val alone = here.dotBefore(operand.at) < 0 || owner?.name == "this"
        val binding = if (alone) here.resolve(operand.name, operand.at) else null
        if (binding != null) return typesOf(here, binding, renames)
        val owners = if (alone || owner == null) emptySet() else ownerTypes(here, owner)
        return propertyTypes(operand.name, owners, renames)
    }

    /** The types [binding]'s declaration spells, else those of the expression it takes its value from. */
    private fun typesOf(here: KotlinScopes, binding: KotlinScopes.Binding, renames: Int): Types {
        val spelled = Types(binding.types, binding.held)
        val init = binding.init
        return when {
            binding.types.isNotEmpty() -> spelled
            init != null -> spelled + typesBefore(here, here.elvis(init), renames + 1)
            else -> loopValue(here, binding.at, renames)
        }
    }

    /** The variable at [at] of `for (x in xs)` or `xs.forEach { x -> }`. */
    private fun loopValue(here: KotlinScopes, at: Int, renames: Int): Types {
        val open = here.openerOf(at)
        return when {
            open < 0 || here.text(open + 1..<at).isNotBlank() -> Types()
            here.code[open] == '{' -> receiver(here, open, renames) ?: Types()
            else -> typesBefore(here, here.expressionEnd(at), renames + 1).inside
        }
    }

    /** What `it` is at [at]: the value the nearest scope or loop call around it hands to its lambda. */
    private fun lambdaValue(here: KotlinScopes, at: Int, renames: Int): Types =
        generateSequence(here.openerOf(at)) { here.openerOf(it) }.takeWhile { it >= 0 }
            .filter { here.code[it] == '{' }
            .firstNotNullOfOrNull { receiver(here, it, renames) } ?: Types()

    /** What the call whose lambda opens at [open] hands it, or null when that is not its receiver. */
    private fun receiver(here: KotlinScopes, open: Int, renames: Int): Types? {
        val call = here.operandBefore(open) ?: return null
        val dot = here.dotBefore(call.at)
        return when {
            dot < 0 -> null
            call.name in Shapes.LENDS_RECEIVER -> typesBefore(here, dot, renames + 1)
            call.name in Shapes.LENDS_HELD -> typesBefore(here, dot, renames + 1).inside
            else -> null
        }
    }

    /** What the call [operand] on [owner] makes, unless [owner] is a type this tree does not declare
     *  (`FileChannel.open`). */
    private fun made(operand: KotlinScopes.Operand, owner: KotlinScopes.Operand?): Types = when {
        owner != null && owner.name.first().isUpperCase() && owner.name !in declared -> Types()
        operand.name in closeable -> Types(setOf(operand.name))
        else -> Types(returned[operand.name].orEmpty())
    }

    private fun ownerTypes(here: KotlinScopes, owner: KotlinScopes.Operand): Set<String> = when {
        owner.name in declared -> setOf(owner.name)
        owner.call -> emptySet()
        else -> here.resolve(owner.name, owner.at)?.types.orEmpty()
    }

    /** The types of every property [name]: only those [owners] declare, inherit or extend, when the owner is known. */
    private fun propertyTypes(name: String, owners: Set<String>, renames: Int): Types {
        val family = owners.flatMap(::family).toSet()
        val declares = Regex("\\b(?:val|var)\\s+$name\\b")
        return sources.filterValues { name in it && declares.containsMatchIn(it) }.keys.flatMap { path ->
            val there = scopesOf(path)
            there.bindings(name)
                .filter { it.property && there.functionAt(it.at) == null }
                .filter { family.isEmpty() || there.typeDeclaring(it.at) in family }
                .map { typesOf(there, it, renames) }
        }.fold(Types(), Types::plus)
    }

    /** [type], everything above it, and what directly extends it: a handle typed as an interface holds one of those. */
    private fun family(type: String): Set<String> {
        val seen = linkedSetOf(type)
        val queue = ArrayDeque(seen)
        while (queue.isNotEmpty()) queue += supers[queue.removeFirst()].orEmpty().filter(seen::add)
        return seen + supers.filterValues { type in it }.keys
    }

    private object Shapes {
        /** A handle renamed more often than this is read as unknown. */
        const val MAX_RENAMES = 5
        val CLOSING = Regex("\\.\\s*use\\b|\\.\\s*close\\s*\\(|::\\s*close\\b")
        val RETURNS = Regex("\\)\\s*[:=]\\s*(?:[A-Za-z_]\\w*\\.)*([A-Z]\\w*)(?=\\s*(?:[?({=\\n]|$))")

        /** Calls that answer the value they are called on, or the same collection less some of what it holds. */
        val SAME_VALUE = setOf("also", "apply", "takeIf", "takeUnless", "toList", "toSet", "filter", "reversed")

        /** Blocks that follow the one an expression takes its value from, and those that answer their last
         *  expression. */
        val AFTER_VALUE = setOf("catch", "finally")
        val BLOCK_VALUE = setOf("try", "run", "synchronized", "withLock")

        /** Calls and properties that answer something the value they are called on holds. */
        val HELD_VALUE = setOf(
            "get", "getAndSet", "getOrNull", "getOrThrow", "remove", "removeFirst", "removeLast", "values", "value",
        )

        /** Calls whose lambda is given the value they are called on, and those that give it each value held. */
        val LENDS_RECEIVER = setOf("let", "also", "use", "takeIf", "takeUnless")
        val LENDS_HELD = setOf("forEach", "onEach", "map", "mapNotNull", "onSuccess")
    }
}
