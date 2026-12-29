// NEW: V4-92 — a module's PUBLIC surface must have a consumer in another module, or be internal.
// RATCHET. (ported from checks/public-surface.ts, restructure PR 6 §4.3.)
//
// CLASS. Every library module here runs under `explicitApi()`, so every declaration spells its
// visibility out loud — and `public` is what an author types when they are not thinking about the
// module boundary, because it is what the compiler asks for and the error that demands it says
// nothing about who the reader is. A public declaration nobody outside the module consumes is not
// an API, it is a leak of the module's internals into its ABI: `internal` is the same code with the
// boundary stated. Nothing was measuring it — detekt has no such rule, the module law governs
// GRADLE edges and not visibility, and the Konsist laws read packages rather than consumer sets —
// so the surface grew for a whole campaign under a green gate. Too many declarations offend today
// for `internal or bust` to be the gate, and that many exemptions would be the laundering a
// baseline exists to prevent, so what is enforced is the DIRECTION.
//
// SCOPE. The module universe is the BUILD's, read through [ProjectMap] — never a regex over
// settings.gradle.kts, which is a second reading of the same fact and can disagree with the build
// that actually runs. PRODUCERS are the library modules: every module the build declares, minus the
// `nonLibrary` set read off build-logic/…/splice.module-law.gradle.kts, which is the build's own
// statement of what has no explicit `public` to read. CONSUMERS are every module including the
// nonLibrary ones (:app is the composition root and consuming a library's API is its whole job),
// through main AND testFixtures sources — a fixture is shipped, cross-module code.
//
// src/test IS DELIBERATELY NOT A CONSUMER, and that is the point rather than an oversight. A
// same-module test needs no visibility at all, and a SIBLING module's test reaching a type is the
// shape the audit found six times over — each declaration public solely so a test could reach it.
// Counting test callers would make this wall green over exactly the population it exists to name.
//
// DENOMINATOR, FROM THE SOURCE (§24). Every top-level `public` declaration in a library module's
// src/main/kotlin, read from Konsist's declaration model, so every Kotlin spelling is admitted:
// `fun interface`, a generic function and an extension included. THREE GUARDS refuse a vacuous pass:
// a module law that does not parse, zero library modules, and zero public declarations across all of
// them — a checker that silently loses its denominator is a checker that passes.
//
// PARSE. A declaration is JUSTIFIED when another module's consuming text NAMES it by
// fully-qualified name (`import splice.x.Y` and a bare `splice.x.Y` use are the same token, matched
// on whole-token boundaries, in code: a comment or a string names nothing) or star-imports its
// package. Justification then PROPAGATES through public signatures to a fixpoint: a public member's
// parameter or return type is part of the contract even when no source file spells it, because the
// call site binds it by inference and a name-based scan cannot see that. The signature is read from
// Konsist's declaration model, never from text: the declaration's parents, type parameters and
// visible constructor parameters, a function's receiver, parameter and return types, a property's
// type, and the same for its public members. Each name in it means what it means in the file that
// writes it: its import, then its own package, then a star import. Only TYPES are read, so a
// default, an initializer or an expression body is never contract (V4-210) and a default lambda's
// braces cannot end a signature early (the line scan this replaced stopped at the first `{` and hid
// every parameter after it). Over-justifying costs a missed declaration, under-justifying cost five
// good ones; the union over overloads is deliberate.
//
// VIOLATIONS. GROWTH — a declaration no other module consumes that the baseline does not record —
// is RED BY NAME on the commit that adds it. A SHRINK passes: a baseline entry that has stopped
// offending is progress, and lowering the baseline is the reader's own edit. The checker's
// `--ratchet` failed the same way and printed `--write-baseline` as the remedy; here the remedy is
// the reader's own edit, so the ratchet stays visible in a diff instead of being rewritten by a
// gate run. `kept` carries the entries that cannot be burned, each with its reason: a BLANK reason
// is an absence wearing a label, and a reason for an entry the baseline does not hold is a
// half-finished burn-down wearing a justification. Both are red.
//
// NOT CAUGHT, stated here rather than discovered later. MEMBERS of public types, referenced as
// `x.trimToLast(...)` with no FQN and no import: no name-based rule can attribute them to their
// owner without a resolved type graph. A declaration consumed ONLY BY A STRING — reflection, a
// serializer name, a DI key, but not a compiler plugin's `FqName("...")` — reads as unjustified; the
// remedy is the same as for any false red, make it internal and let the compiler say so. SAME-PACKAGE CROSS-MODULE USE needs no import and
// would be invisible here; measured at the port, no package in this tree is declared by two
// modules, so the hole is empty today and this paragraph is the marker.
package splice.quality

import com.lemonappdev.konsist.api.declaration.KoBaseDeclaration
import com.lemonappdev.konsist.api.declaration.KoClassDeclaration
import com.lemonappdev.konsist.api.declaration.KoFunctionDeclaration
import com.lemonappdev.konsist.api.declaration.KoInterfaceDeclaration
import com.lemonappdev.konsist.api.declaration.KoObjectDeclaration
import com.lemonappdev.konsist.api.declaration.KoParentDeclaration
import com.lemonappdev.konsist.api.declaration.KoPropertyDeclaration
import com.lemonappdev.konsist.api.declaration.KoTypeAliasDeclaration
import com.lemonappdev.konsist.api.provider.KoDeclarationProvider
import com.lemonappdev.konsist.api.provider.KoLocationProvider
import com.lemonappdev.konsist.api.provider.KoNameProvider
import com.lemonappdev.konsist.api.provider.KoParentProvider
import com.lemonappdev.konsist.api.provider.KoPrimaryConstructorProvider
import com.lemonappdev.konsist.api.provider.KoReceiverTypeProvider
import com.lemonappdev.konsist.api.provider.KoSecondaryConstructorsProvider
import com.lemonappdev.konsist.api.provider.KoTypeParameterProvider
import com.lemonappdev.konsist.api.provider.modifier.KoAbstractModifierProvider
import com.lemonappdev.konsist.api.provider.modifier.KoOpenModifierProvider
import com.lemonappdev.konsist.api.provider.modifier.KoVisibilityModifierProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The recorded debt on the test classpath, and the path a violation tells the reader to edit. */
private const val BASELINE_RESOURCE = "/public-surface-baseline.json"
private const val BASELINE_PATH = "quality/architecture/src/test/resources/public-surface-baseline.json"

/** `\w`, ASCII, exactly as both the checker's JS engine and Java's default read it. */
private const val WORD_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz"

private fun isWord(ch: Char): Boolean = ch in WORD_CHARS

private fun isWordOrDot(ch: Char): Boolean = ch == '.' || isWord(ch)

/** The `(?<![\w.])` half of the token: start of text, or a character outside a dotted identifier. */
private fun freeStart(ch: Char?): Boolean = ch == null || !isWordOrDot(ch)

/** The `(?![\w])` half: end of text, or a non-word character. A trailing `.` PASSES, so an FQN used
 *  as the prefix of a longer path (`splice.x.Y.Companion`) is a use of `splice.x.Y`, as there. */
private fun freeEnd(ch: Char?): Boolean = ch == null || !isWord(ch)

/** The type names a declaration's contract spells: everything a DOWNSTREAM module can call, construct,
 *  extend or name, read from Konsist's declaration model. That is its own supertypes (by type, never by
 *  the arguments of a supertype call), type parameters and reachable constructors, a function's receiver,
 *  parameter and return types, a property's type, a typealias's target, and the same for its reachable
 *  members, nested ones included. Reachable means public, or protected on an open or abstract class,
 *  because a subclass in another module calls it. Only TYPES are read. A default value, an initializer
 *  or a body is an expression and never contract (V4-210), and the model knows where each one ends, so a
 *  lambda's braces or a string's commas cannot end a signature early the way a line scan let them. */
private fun signatureOf(declaration: KoBaseDeclaration): String =
    contractOf(declaration).joinToString("\n")

private fun isPublic(declaration: KoBaseDeclaration): Boolean =
    declaration is KoVisibilityModifierProvider && declaration.hasPublicModifier

/** A subclass in another module can reach a protected member or constructor of this class. */
private fun extensible(declaration: KoBaseDeclaration): Boolean =
    (declaration is KoOpenModifierProvider && declaration.hasOpenModifier) ||
        (declaration is KoAbstractModifierProvider && declaration.hasAbstractModifier)

private fun reachable(member: KoBaseDeclaration, owner: KoBaseDeclaration): Boolean =
    member is KoVisibilityModifierProvider &&
        (member.hasPublicModifier || (member.hasProtectedModifier && extensible(owner)))

private fun contractOf(declaration: KoBaseDeclaration): List<String> {
    val out = mutableListOf<String?>()
    if (declaration is KoParentProvider) out += declaration.parents(false).map(::parentType)
    if (declaration is KoTypeParameterProvider) out += declaration.typeParameters.map { it.text }
    out += constructorTypes(declaration)
    if (declaration is KoReceiverTypeProvider) out += declaration.receiverType?.text
    if (declaration is KoFunctionDeclaration) {
        out += declaration.parameters.map { it.type.text }
        out += declaration.returnType?.text
    }
    if (declaration is KoPropertyDeclaration) out += declaration.type?.text
    if (declaration is KoTypeAliasDeclaration) out += declaration.text.substringAfter('=')
    if (declaration is KoDeclarationProvider) {
        declaration.declarations(includeNested = false, includeLocal = false)
            .filter { reachable(it, declaration) }
            .forEach { out += contractOf(it) }
    }
    return out.filterNotNull()
}

/** A supertype as a TYPE: its name and type arguments, without the arguments of a supertype call. */
private fun parentType(parent: KoParentDeclaration): String =
    parent.text.substringBefore('<').substringBefore('(').substringBefore(" by ") +
        parent.typeArguments.orEmpty().joinToString(separator = ",", prefix = "<", postfix = ">") { it.text }

/** The parameter types of every constructor a caller or a subclass can reach: primary or secondary. */
private fun constructorTypes(declaration: KoBaseDeclaration): List<String> {
    val primary = (declaration as? KoPrimaryConstructorProvider)?.primaryConstructor
    val secondary = (declaration as? KoSecondaryConstructorsProvider)?.secondaryConstructors.orEmpty()
    return (listOfNotNull(primary) + secondary)
        .filter { it.hasPublicOrDefaultModifier || (it.hasProtectedModifier && extensible(declaration)) }
        .flatMap { constructor -> constructor.parameters.map { it.type.text } }
}

internal object PublicSurface {
    const val MODULE_LAW = "build-logic/src/main/kotlin/splice.module-law.gradle.kts"
    const val MAIN = "src/main/kotlin"
    const val TEST_FIXTURES = "src/testFixtures/kotlin"

    private val NON_LIBRARY = Regex("val nonLibrary = setOf\\(")
    private val PACKAGE = Regex("^package\\s+([A-Za-z0-9_.]+)", RegexOption.MULTILINE)
    private val STAR_IMPORT = Regex("^import\\s+([A-Za-z0-9_.]+)\\.\\*", RegexOption.MULTILINE)
    private val IMPORT = Regex("^import\\s+([A-Za-z0-9_.]+)(?:\\s+as\\s+([A-Za-z0-9_]+))?\\s*$", RegexOption.MULTILINE)
    private val COMPILER_LOOKUP = Regex("\\bFqName\\(\"([A-Za-z0-9_.]+)\"\\)")
    private val TYPE_PATH = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_]*)*")
    private val LINE_SPLIT = Regex("\\r\\n|\\r|\\n")

    private fun qualified(pkg: String, name: String): String = if (pkg.isEmpty()) name else "$pkg.$name"

    /** What a name can mean in one file, read off its [code]. */
    class FileNames(code: String) {
        val pkg: String = PACKAGE.find(code)?.groupValues?.get(1).orEmpty()
        private val stars = STAR_IMPORT.findAll(code).map { it.groupValues[1] }.toList()

        /** The name an import binds, its alias when it has one, to what it imports. */
        private val imports = IMPORT.findAll(code).associate { match ->
            val (path, alias) = match.destructured
            alias.ifEmpty { path.substringAfterLast('.') } to path
        }

        /** The declarations of [known] that the types written in [signature] name. A path through a declaration, as
         *  `Outer.Inner` is, names the declaration too. */
        fun resolve(signature: String, known: Set<String>): Set<String> =
            TYPE_PATH.findAll(signature).flatMapTo(mutableSetOf<String>()) { match ->
                val path = match.value.filterNot { it.isWhitespace() }
                val head = path.substringBefore('.')
                generateSequence(meaning(head, known) + path.removePrefix(head)) { longer ->
                    longer.substringBeforeLast('.', "").ifEmpty { null }
                }.filter { it in known }
            }

        private fun meaning(name: String, known: Set<String>): String =
            imports[name] ?: (listOf(pkg) + stars).map { qualified(it, name) }.firstOrNull { it in known } ?: name
    }

    /** One public top-level declaration, and where it lives. */
    data class Declaration(
        val module: String,
        val names: FileNames,
        val name: String,
        val kind: String,
        val rel: String,
        val line: Int,
        val signature: String,
    ) {
        val fqn: String get() = qualified(names.pkg, name)

        /** Baseline identity: module + FQN. Deliberately NOT the file or the line — those churn on a
         *  move that changes nothing about the surface, and a baseline that goes stale on a rename
         *  teaches the reader to regenerate it without reading. */
        val id: String get() = "$module $fqn"
        val locus: String get() = "$rel:$line"
    }

    /** One module's consuming text and the packages it star-imports. */
    data class Consumer(val blob: String, val stars: Set<String>)

    /** The measurement: the offenders, the declarations examined, and what makes it untrusted. */
    data class Surface(val offenders: List<Declaration>, val examined: Int, val problems: List<String>)

    /** The recorded debt, and the two ways the `kept` block can lie. */
    data class Baseline(val offenders: Set<String>, val kept: Map<String, String>, val recorded: String) {
        /** A declaration no other module consumes that this baseline does not record. */
        fun growth(measured: Map<String, Declaration>): List<String> {
            val grown = measured.keys.filterNot { it in offenders }.sorted()
            if (grown.isEmpty()) return emptyList()
            val named = grown.joinToString("\n    ") { entry ->
                val declaration = measured.getValue(entry)
                "$entry  (${declaration.kind} at ${declaration.locus})"
            }
            return listOf(
                "GROWTH: ${grown.size} public declaration(s) no other module consumes are not in the baseline. " +
                    "Make each one `internal` (the same code, with the module boundary stated), or — if a " +
                    "consumer is genuinely coming — add the line to $BASELINE_PATH BY HAND, which is a dated " +
                    "diff saying the surface grew:\n    " + named,
            )
        }

        /** A reason that is blank, and a reason for something this baseline does not hold. */
        fun keptProblems(): List<String> {
            val out = mutableListOf<String>()
            val blank = kept.filterValues { it.isBlank() }.keys.sorted()
            if (blank.isNotEmpty()) {
                out += "BLANK REASON: ${blank.size} `kept` entry(ies) carry no reason. A blank reason is an " +
                    "absence wearing a label — it reads as discharged in a diff and discharges nothing, which " +
                    "is worse than no reason at all because it stops the next reader asking:\n    " +
                    blank.joinToString("\n    ")
            }
            val orphan = kept.keys.filterNot { it in offenders }.sorted()
            if (orphan.isNotEmpty()) {
                out += "ORPHAN KEPT: ${orphan.size} `kept` entry(ies) explain something the baseline does not " +
                    "hold. A burnt entry is REMOVED from `offenders`, so a reason left behind is either stale " +
                    "bookkeeping or a half-finished burn-down wearing a justification:\n    " +
                    orphan.joinToString("\n    ")
            }
            return out
        }

        companion object {
            private val RECORDED = Regex("^\\d{4}-\\d{2}-\\d{2}$")

            /** The recorded debt, or the problems that stop the ratchet from grading against it. */
            fun parse(text: String?): Pair<Baseline?, List<String>> {
                if (text == null) {
                    return null to listOf(
                        "$BASELINE_PATH: missing — the ratchet has no baseline to grade against",
                    )
                }
                val read = runCatching { readDocument(text) }
                return read.getOrNull() ?: (
                    null to listOf(
                        "$BASELINE_PATH: is not valid JSON (${read.exceptionOrNull()?.message}) — a baseline " +
                            "nobody can parse grades nothing",
                    )
                    )
            }

            /** Throws on anything the JSON cannot answer; [parse] turns that into the one problem. */
            private fun readDocument(text: String): Pair<Baseline?, List<String>> {
                val document = Json.parseToJsonElement(text).jsonObject
                val recorded = (document["recorded"] as? JsonPrimitive)?.content.orEmpty()
                val problems = mutableListOf<String>()
                if (!RECORDED.matches(recorded)) {
                    problems += "$BASELINE_PATH: `recorded` is '$recorded' — every baseline carries the ISO date " +
                        "it was measured; an undated baseline is how the next regression hides"
                }
                val entries = offendersOf(document)
                if (entries == null) {
                    problems += "$BASELINE_PATH: `offenders` must be a list of '<module> <fqn>' strings"
                    return null to problems
                }
                return Baseline(entries.toSet(), keptOf(document, problems), recorded) to problems
            }

            private fun offendersOf(document: JsonObject): List<String>? {
                val array = document["offenders"] as? JsonArray ?: return null
                val strings = array.mapNotNull { element ->
                    (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                }
                return if (strings.size == array.size) strings else null
            }

            /** `kept` is the companion to `offenders`. Absent is legal — a baseline that needs no
             *  reasons has none; present but malformed is not, because a reason nobody can read is
             *  the absence it was written to remove. */
            private fun keptOf(document: JsonObject, problems: MutableList<String>): Map<String, String> {
                val raw = document["kept"] ?: return emptyMap()
                val entries = raw as? JsonObject
                if (entries == null) {
                    problems += "$BASELINE_PATH: `kept` must be an object mapping '<module> <fqn>' to a reason string"
                    return emptyMap()
                }
                return entries.mapValues { (_, value) ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                }
            }
        }
    }

    /** The set the BUILD exempts from explicitApi, read off the module law and never retyped here. */
    fun nonLibrary(lawText: String?): Pair<Set<String>, List<String>> {
        if (lawText == null) {
            return emptySet<String>() to listOf(
                "$MODULE_LAW: missing — nonLibrary is what tells a producer from a consumer",
            )
        }
        val law = ModuleLawFile.withoutComments(lawText)
        if (!NON_LIBRARY.containsMatchIn(law)) {
            return emptySet<String>() to listOf(
                "$MODULE_LAW: `val nonLibrary = setOf(...)` not found — the producer/consumer split cannot be " +
                    "derived, so no surface from this run can be trusted",
            )
        }
        return ModuleLawFile.namedSet(law, "nonLibrary") to emptyList()
    }

    private fun declarations(map: ProjectMap, module: String): List<Declaration> {
        val root = File(map.dir(module), MAIN)
        if (!root.isDirectory) return emptyList()
        val trees = LawScopes.of(map, root).files.associateBy { File(it.path).canonicalPath }
        return map.kotlinFiles(module, MAIN).flatMap { file ->
            val tree = checkNotNull(trees[file.canonicalPath]) { "${file.path}: Konsist has no such file" }
            declarationsIn(module, KotlinText.rel(map, file), file.readText(), tree.declarations(false, false))
        }
    }

    /** Every public top-level declaration the model holds. Overloads share a name and a baseline identity, so they
     *  share a signature: the union over-justifies, which this wall chooses over missing a type. */
    private fun declarationsIn(
        module: String,
        rel: String,
        text: String,
        top: List<KoBaseDeclaration>,
    ): List<Declaration> {
        val code = KotlinSyntax.codeOnly(text)
        val names = FileNames(code)
        val lines = code.split(LINE_SPLIT)
        return top.filter(::isPublic).groupBy { (it as KoNameProvider).name }.flatMap { (name, nodes) ->
            val signature = nodes.joinToString("\n") { signatureOf(it) }
            nodes.map { Declaration(module, names, name, kindOf(it), rel, lineOf(it, lines), signature) }
        }
    }

    private fun kindOf(declaration: KoBaseDeclaration): String = when (declaration) {
        is KoClassDeclaration -> "class"
        is KoInterfaceDeclaration -> "interface"
        is KoObjectDeclaration -> "object"
        is KoFunctionDeclaration -> "fun"
        is KoPropertyDeclaration -> "property"
        is KoTypeAliasDeclaration -> "typealias"
        else -> error("Konsist gave a public top-level declaration of an unknown kind: $declaration")
    }

    /** The line that says `public`: Konsist's own `path:line:column` starts at the KDoc above it. */
    private fun lineOf(declaration: KoBaseDeclaration, code: List<String>): Int {
        val start = (declaration as KoLocationProvider).location.split(':').let { it[it.size - 2].toInt() }
        return (start..code.size).first { "public" in code[it - 1] }
    }

    /** The code of [source], and each name it hands the compiler to look up: the compiler plugin names what it checks by
     *  `FqName("...")`, which breaks with the declaration as an import does. */
    private fun consumingText(source: String): String {
        val code = KotlinSyntax.codeOnly(source)
        val lookups = COMPILER_LOOKUP.findAll(source).filter { code.startsWith("FqName(", it.range.first) }
        return code + lookups.joinToString("") { "\n" + it.groupValues[1] }
    }

    private fun consumerOf(map: ProjectMap, module: String): Consumer {
        val files = map.kotlinFiles(module, MAIN) + map.kotlinFiles(module, TEST_FIXTURES)
        val blob = files.joinToString("\n") { consumingText(it.readText()) }
        return Consumer(blob, STAR_IMPORT.findAll(blob).map { it.groupValues[1] }.toSet())
    }

    /** `(?<![\w.])<fqn>(?![\w])` over [blob], spelled as its own definition. The roots scan runs this
     *  for every declaration over every other module's whole consuming text — gigabytes on this tree
     *  — and a backtracking engine cannot use the literal to skip past a leading lookbehind. */
    fun names(blob: String, fqn: String): Boolean {
        var at = blob.indexOf(fqn)
        while (at >= 0) {
            val open = freeStart(blob.getOrNull(at - 1))
            val close = freeEnd(blob.getOrNull(at + fqn.length))
            if (open && close) return true
            at = blob.indexOf(fqn, at + 1)
        }
        return false
    }

    /** The offenders, the declarations examined, and the refusals. */
    fun unjustified(map: ProjectMap, lawText: String?): Surface {
        val (exempt, lawProblems) = nonLibrary(lawText)
        val libraries = map.modules.sorted().filterNot { it in exempt }
        val graded = lawProblems.isEmpty() && libraries.isNotEmpty()
        val all = if (graded) libraries.flatMap { declarations(map, it) } else emptyList()
        val refusal = refusal(lawProblems, exempt, libraries, all)
        if (refusal.isNotEmpty()) return Surface(emptyList(), 0, refusal)
        val justified = justify(all, map.modules.sorted().associateWith { consumerOf(map, it) })
        closeOver(all, justified)
        return Surface(all.filterNot { it.fqn in justified }.sortedBy { it.id }, all.size, emptyList())
    }

    /** The three ways this measurement refuses: no law, no library module, no public declaration. */
    private fun refusal(
        lawProblems: List<String>,
        exempt: Set<String>,
        libraries: List<String>,
        all: List<Declaration>,
    ): List<String> = when {
        lawProblems.isNotEmpty() -> lawProblems
        libraries.isEmpty() -> listOf(
            "the build declares zero library modules after removing nonLibrary (${exempt.sorted()}) — refusing " +
                "to pass vacuously, because a green over an empty denominator is what this wall exists to prevent",
        )
        all.isEmpty() -> listOf(
            "parsed 0 public top-level declarations across ${libraries.size} library module(s) — every one of " +
                "them runs under explicitApi(), so a zero here is a broken parser rather than a clean surface, " +
                "and it must not read as green",
        )
        else -> emptyList()
    }

    /** THE ROOTS: a declaration another module NAMES, or whose package it star-imports. */
    private fun justify(all: List<Declaration>, consumers: Map<String, Consumer>): MutableSet<String> {
        val justified = mutableSetOf<String>()
        for (declaration in all) {
            val found = consumers.entries.firstOrNull { (module, text) ->
                module != declaration.module && consumes(text, declaration)
            }
            if (found != null) justified += declaration.fqn
        }
        return justified
    }

    private fun consumes(consumer: Consumer, declaration: Declaration): Boolean =
        declaration.names.pkg in consumer.stars || names(consumer.blob, declaration.fqn)

    /** THE CLOSURE OVER PUBLIC SIGNATURES, iterated to a fixpoint rather than one hop: a chain
     *  (consumed type -> parameter type -> field type) is the same argument applied twice, and
     *  stopping at depth one would just relocate the blind spot. */
    private fun closeOver(all: List<Declaration>, justified: MutableSet<String>) {
        val known = all.mapTo(mutableSetOf()) { it.fqn }
        val mentions = all.map { it.names.resolve(it.signature, known) }
        var changed = true
        while (changed) {
            changed = all.indices.count { all[it].fqn in justified && justified.addAll(mentions[it]) } > 0
        }
    }

    /** Every problem [surface] has against the recorded debt, empty when the ratchet holds. */
    fun audit(surface: Surface, baselineText: String?): List<String> {
        val (parsed, baselineProblems) = Baseline.parse(baselineText)
        val baseline = parsed ?: Baseline(emptySet(), emptyMap(), "")
        val measured = surface.offenders.associateBy { it.id }
        return surface.problems + baselineProblems + baseline.growth(measured) +
            baseline.keptProblems()
    }
}

class PublicSurfaceLawTest {
    private val map = ProjectMap.fromSystemProperties()

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the unjustified public surface is exactly the recorded baseline - V4-92`() {
        val surface = PublicSurface.unjustified(map, lawText())
        assertEquals(emptyList<String>(), surface.problems, "the measurement must be trusted before it is graded")
        assertTrue(surface.examined > 100) {
            "the map yielded ${surface.examined} public top-level declaration(s) — the module walk is not pointed " +
                "at the real source sets, so a green here would be a green over a tree nobody read."
        }
        val problems = PublicSurface.audit(surface, baselineText())
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "PUBLIC SURFACE RATCHET (V4-92) violated:\n  - ")
        }
    }

    /** The synthetic tree the red proof writes into: THREE directory shapes on purpose — a nested
     *  one, a bare one and a gateway/ one — so a law that guessed `<parent>/<id>` reads an empty
     *  tree for two of the three and cannot pass these arms. */
    private class Tree(val root: File, modules: String = MODULES) {
        private val synthetic = ProjectMap.parse(root, modules, setOf("build"))

        fun write(vararg files: Pair<String, String>) {
            for (home in listOf("modules", "other", "gateway")) File(root, home).deleteRecursively()
            for ((rel, body) in files) File(root, rel).apply { parentFile.mkdirs() }.writeText(body)
        }

        fun audit(baseline: String?, law: String? = LAW): List<String> =
            PublicSurface.audit(PublicSurface.unjustified(synthetic, law), baseline)
    }

    @Test
    fun `what a consumer justifies is green and a shrunk baseline passes - V4-92`(@TempDir root: File) {
        with(Tree(root)) {
            write(LIB_API to API, OTHER_USE to USE)
            assertEquals(emptyList<String>(), audit(baseline()), "an imported public type, and `internal`, are green")
            assertEquals(emptyList<String>(), audit(baseline(API_ID)), "an entry that gained a consumer passes")
            assertEquals(emptyList<String>(), audit(baseline(DELETED_ID)), "an entry whose declaration is gone passes")

            write(LIB_API to LEAK, OTHER_FIXTURE to FIXTURE_USE)
            assertEquals(emptyList<String>(), audit(baseline()), "a sibling's testFixtures consumer is shipped code")

            write(LIB_API to LEAK, OTHER_USE to STAR_USE)
            assertEquals(emptyList<String>(), audit(baseline()), "a star import of the package justifies it")

            write(LIB_API to LEAK, OTHER_USE to LOOKUP_USE)
            assertEquals(emptyList<String>(), audit(baseline()), "a compiler lookup by name consumes it")

            write(LIB_API to LEAK, OTHER_USE to TEMPLATE_USE)
            assertEquals(emptyList<String>(), audit(baseline()), "an expression inside a string template is code")

            write(LIB_API to API, OTHER_USE to USE, LIB_LEAK to LEAK)
            assertEquals(emptyList<String>(), audit(baseline(LEAK_ID)), "a RECORDED offender is not growth")

            // Each of these is part of what a consumer or a downstream subclass can reach, so Hidden rides Store.
            val reachable = mapOf(
                "a public member's return type" to store("public"),
                "a wrapped member parameter list" to WRAPPED_STORE,
                "a parameter after a default lambda" to LAMBDA_STORE,
                "a protected constructor of an open class" to PROTECTED_CONSTRUCTOR_STORE,
                "a public secondary constructor" to SECONDARY_CONSTRUCTOR_STORE,
                "a protected member of an open class" to PROTECTED_MEMBER_STORE,
                "the target of a public typealias" to ALIAS_STORE,
            )
            val unread = reachable.filter { (_, source) ->
                write(LIB_STORE to source, OTHER_USE to STORE_USE)
                audit(baseline()).isNotEmpty()
            }.keys
            assertEquals(emptySet<String>(), unread, "each of these carries its type to the consumer")
        }
        `a signature justifies the type it means, not one of the same name elsewhere - V4-92`(
            File(root, "signature-justifies"),
        )
    }

    @Test
    fun `the law can actually fail - growth is red BY NAME - V4-92`(@TempDir root: File) {
        with(Tree(root)) {
            write(LIB_API to API, OTHER_USE to USE, LIB_LEAK to LEAK)
            assertHit(audit(baseline()), "GROWTH", LEAK_ID, "class at") {
                "a synthetic unjustified public type with an empty baseline must be RED BY NAME"
            }

            // A sibling module's src/test caller is the population this wall exists to name.
            write(LIB_API to LEAK, OTHER_TEST to TEST_USE)
            assertHit(audit(baseline()), "GROWTH", LEAK_ID) {
                "a caller in a sibling's src/test is NOT a justification"
            }

            // The CLOSURE guard: the same member made internal leaves the type offending.
            write(LIB_STORE to store("internal"), OTHER_USE to STORE_USE)
            assertHit(audit(baseline()), "GROWTH", HIDDEN_ID) {
                "a type reached only through an INTERNAL member is not part of the public contract"
            }

            write(LIB_STORE to WRAPPED_STORE)
            assertHit(audit(baseline()), "GROWTH", HIDDEN_ID) { "with the consumer gone the type offends again" }

            // `Base(Hidden())` is an expression: Hidden is built inside Store and no caller binds it.
            write(LIB_STORE to SUPER_CALL_STORE, OTHER_USE to STORE_USE)
            assertHit(audit(baseline()), "GROWTH", HIDDEN_ID) {
                "a type named only in a supertype's constructor arguments is not part of the contract"
            }

            write(LIB_API to API, OTHER_USE to NEAR_MISS_USE)
            assertHit(audit(baseline()), "GROWTH", API_ID) {
                "a consumer that names `fix.lib.ApiOther` does not justify `fix.lib.Api`"
            }

            write(LIB_API to LEAK, OTHER_USE to PROSE_USE)
            assertHit(audit(baseline()), "GROWTH", LEAK_ID) { "a comment and a string that name it consume nothing" }

            write(LIB_API to API, OTHER_USE to USE, LIB_LEAK to FUNCTIONS)
            assertHit(audit(baseline()), "GROWTH", ":lib fix.lib.same", ":lib fix.lib.trimmed") {
                "a generic function and an extension are public declarations like any other"
            }

            write(LIB_API to API, OTHER_USE to USE, LIB_LEAK to LEAK)
            assertHit(audit(baseline(), law = COMMENTED_LAW), "GROWTH", LEAK_ID) {
                "an exemption that is commented out exempts nothing"
            }
        }
    }

    private fun `a signature justifies the type it means, not one of the same name elsewhere - V4-92`(root: File) {
        with(Tree(root)) {
            write(LIB_STORE to store("public"), LIB_FAR to FAR_HIDDEN, OTHER_USE to STORE_USE)
            val hits = audit(baseline())
            assertHit(hits, "GROWTH", FAR_ID) { "Store returns its own package's Hidden, not fix.far's" }
            assertFalse(hits.any { HIDDEN_ID in it }) {
                "Store's own Hidden is its contract, got: ${KotlinText.pyReprList(hits)}"
            }

            val imported = store("public").replaceFirst("\n\n", "\n\nimport fix.far.Hidden\n\n")
            val aliased = imported.replace("far.Hidden", "far.Hidden as Far").replace(": Hidden", ": Far")
            for (source in listOf(imported, aliased)) {
                write(LIB_STORE to source, LIB_FAR to FAR_HIDDEN, OTHER_USE to STORE_USE)
                val named = audit(baseline())
                assertHit(named, "GROWTH", HIDDEN_ID) { "the import makes the name fix.far's in:\n$source" }
                assertFalse(named.any { FAR_ID in it }) { "the imported type is the contract in:\n$source" }
            }
        }
    }

    @Test
    fun `a const named only in a public default is GROWTH - V4-210`(@TempDir root: File) {
        with(Tree(root)) {
            // The three shapes a default takes: closed by the parameter list's `)`, closed by a `,`,
            // and wrapped over lines. The type declared AFTER them must still ride the closure.
            write(LIB_STORE to DEFAULTED_STORE, OTHER_USE to STORE_USE)
            val hits = audit(baseline())
            for (id in listOf(SIZE_ID, BYTES_ID, LIMIT_ID)) {
                assertHit(hits, "GROWTH", id) { "a const named only in a public default is not part of the contract" }
            }
            assertFalse(hits.any { HIDDEN_ID in it }) {
                "the parameter after a stripped default is still signature, got: ${KotlinText.pyReprList(hits)}"
            }
        }
    }

    @Test
    fun `a kept reason that explains nothing is red - V4-92`(@TempDir root: File) {
        with(Tree(root)) {
            write(LIB_API to LEAK)
            assertHit(audit(kept(listOf(LEAK_ID), mapOf(LEAK_ID to "   "))), "BLANK REASON", LEAK_ID) {
                "a blank `kept` reason is an absence wearing a label"
            }
            val orphan = kept(listOf(LEAK_ID), mapOf(DELETED_ID to "explaining something absent"))
            assertHit(audit(orphan), "ORPHAN KEPT", DELETED_ID) {
                "a reason for an entry the baseline does not hold is a half-finished burn-down"
            }
        }
    }

    @Test
    fun `an untrusted instrument never passes - V4-92`(@TempDir root: File) {
        with(Tree(root)) {
            write(LIB_API to API, OTHER_USE to USE)
            assertHit(audit(baseline(), law = null), "missing") { "a missing module law is a hard error" }
            assertHit(audit(baseline(), law = NO_NON_LIBRARY), "not found") { "a law with no nonLibrary set is red" }
            assertHit(audit(baseline(recorded = "")), "recorded") { "an undated baseline is a hard error" }
            assertHit(audit(null), "missing") { "a missing baseline refuses rather than passing" }
            assertHit(audit("""{"recorded": "2026-09-17", "offenders": "nope"}"""), "must be a list") {
                "a baseline whose offenders are not a list of strings cannot gate"
            }
            write(LIB_API to ONLY_INTERNAL)
            assertHit(audit(baseline()), "broken parser") { "a library tree with zero public declarations" }
        }
        with(Tree(root, APP_ONLY)) {
            write(APP_MAIN to APP_SOURCE)
            assertHit(audit(baseline()), "vacuously") { "a tree whose every module is nonLibrary must REFUSE" }
        }
    }

    private fun lawText(): String = File(map.root, PublicSurface.MODULE_LAW).readText()

    private fun baselineText(): String = checkNotNull(PublicSurface::class.java.getResource(BASELINE_RESOURCE)) {
        "$BASELINE_PATH is not on the test classpath — the ratchet cannot grade debt it cannot read. " +
            "quality/architecture/build.gradle.kts is what declares it."
    }.readText()

    private companion object {
        const val MODULES = ":app=gateway/app;:lib=modules/lib;:other=other"
        const val APP_ONLY = ":app=gateway/app"
        const val LAW = "val moduleLaw: Map<String, Set<String>> = mapOf(\":lib\" to emptySet())\n" +
            "val nonLibrary = setOf(\":app\")\n"
        const val COMMENTED_LAW = "// val nonLibrary = setOf(\":lib\")\n" + LAW
        const val NO_NON_LIBRARY = "val moduleLaw: Map<String, Set<String>> = mapOf(\":lib\" to emptySet())\n"

        const val LIB_API = "modules/lib/src/main/kotlin/Api.kt"
        const val LIB_LEAK = "modules/lib/src/main/kotlin/Leak.kt"
        const val LIB_FAR = "modules/lib/src/main/kotlin/Far.kt"
        const val LIB_STORE = "modules/lib/src/main/kotlin/Store.kt"
        const val OTHER_USE = "other/src/main/kotlin/Use.kt"
        const val OTHER_TEST = "other/src/test/kotlin/T.kt"
        const val OTHER_FIXTURE = "other/src/testFixtures/kotlin/F.kt"
        const val APP_MAIN = "gateway/app/src/main/kotlin/M.kt"

        const val API_ID = ":lib fix.lib.Api"
        const val LEAK_ID = ":lib fix.lib.SelftestLeak"
        const val HIDDEN_ID = ":lib fix.lib.Hidden"
        const val FAR_ID = ":lib fix.far.Hidden"
        const val DELETED_ID = ":lib fix.lib.DeletedLongAgo"
        const val SIZE_ID = ":lib fix.lib.DEFAULT_SIZE"
        const val BYTES_ID = ":lib fix.lib.DEFAULT_BYTES"
        const val LIMIT_ID = ":lib fix.lib.DEFAULT_LIMIT"

        const val API = "package fix.lib\npublic class Api\ninternal class Hidden\n"
        const val LEAK = "package fix.lib\npublic class SelftestLeak(val v: Int)\n"
        const val ONLY_INTERNAL = "package fix.lib\ninternal class OnlyInternal\n"
        const val USE = "package fix.other\nimport fix.lib.Api\ninternal class Use(val a: Api)\n"
        const val NEAR_MISS_USE = "package fix.other\nimport fix.lib.ApiOther\ninternal class Use(val a: ApiOther)\n"
        const val STAR_USE = "package fix.other\nimport fix.lib.*\ninternal class Use(val s: SelftestLeak)\n"
        const val TEST_USE = "package fix.other\nimport fix.lib.SelftestLeak\nclass T { fun t() = SelftestLeak(1) }\n"
        const val FIXTURE_USE = "package fix.other\nimport fix.lib.SelftestLeak\npublic class F(val s: SelftestLeak)\n"
        const val STORE_USE = "package fix.other\nimport fix.lib.Store\ninternal class Use(val s: Store)\n"
        const val PROSE_USE = "package fix.other\n// fix.lib.SelftestLeak\n/** [fix.lib.SelftestLeak] */\n" +
            "// FqName(\"fix.lib.SelftestLeak\")\ninternal val note = \"fix.lib.SelftestLeak\"\n"
        const val LOOKUP_USE = "package fix.other\ninternal val leak = FqName(\"fix.lib.SelftestLeak\")\n"
        const val TEMPLATE_USE = "package fix.other\ninternal val note = \"\${fix.lib.SelftestLeak(1)}\"\n"
        const val FUNCTIONS = "package fix.lib\npublic fun <T> same(value: T): T = value\n" +
            "public fun String.trimmed(): String = trim()\n"
        const val FAR_HIDDEN = "package fix.far\npublic class Hidden\n"
        const val APP_SOURCE = "package fix.app\nclass M\n"

        /** A type named nowhere, reachable only through [Store]'s member — `public` or `internal`. */
        fun store(member: String): String =
            "package fix.lib\n\npublic class Store {\n    $member fun read(): Hidden = Hidden()\n}\n\n" +
                "public class Hidden\n"

        /** The same, with the member's parameter list WRAPPED — the shape a first-line-only scan hides. */
        const val WRAPPED_STORE = "package fix.lib\n\npublic class Store {\n    public fun read(\n" +
            "        flag: Boolean,\n        hidden: Hidden,\n    ): Int = 0\n}\n\npublic class Hidden\n"

        /** V4-150's two consts and V4-210's third, each named ONLY in a default of a consumed type. */
        const val DEFAULTED_STORE = "package fix.lib\n\npublic const val DEFAULT_SIZE: Int = 16\n\n" +
            "public const val DEFAULT_BYTES: Int = 8\n\npublic const val DEFAULT_LIMIT: Long = 30_000\n\n" +
            "public class Store(size: Int = DEFAULT_SIZE) {\n    public data class Policy(\n" +
            "        val bytes: Int = DEFAULT_BYTES,\n        val limit: Long = maxOf(\n            DEFAULT_LIMIT,\n" +
            "            1L,\n        ),\n        val hidden: Hidden,\n    ) {\n    }\n}\n\npublic class Hidden\n"

        /** A default LAMBDA in a primary constructor: its braces sit on the parameter's own line, inside the list. */
        const val LAMBDA_STORE = "package fix.lib\n\npublic class Store(\n    val onFail: () -> Unit = { },\n" +
            "    val hidden: Hidden,\n)\n\npublic class Hidden\n"

        /** A protected constructor takes a type a subclass in another module must pass. */
        const val PROTECTED_CONSTRUCTOR_STORE = "package fix.lib\n\npublic open class Store protected constructor(\n" +
            "    hidden: Hidden?,\n)\n\npublic class Hidden\n"

        /** A class whose only constructor is a public SECONDARY one. */
        const val SECONDARY_CONSTRUCTOR_STORE = "package fix.lib\n\npublic class Store {\n" +
            "    public constructor(hidden: Hidden)\n}\n\npublic class Hidden\n"

        /** A protected member a subclass in another module calls. */
        const val PROTECTED_MEMBER_STORE = "package fix.lib\n\npublic open class Store {\n" +
            "    protected fun read(): Hidden = Hidden()\n}\n\npublic class Hidden\n"

        /** A member that names a public typealias, whose target is the type nothing else spells. */
        const val ALIAS_STORE = "package fix.lib\n\npublic typealias Alias = Hidden\n\npublic class Store {\n" +
            "    public fun read(): Alias = Hidden()\n}\n\npublic class Hidden\n"

        /** Hidden appears only inside the arguments of Store's supertype call. */
        const val SUPER_CALL_STORE = "package fix.lib\n\npublic open class Base(val any: Any)\n\n" +
            "public class Store : Base(Hidden())\n\npublic class Hidden\n"

        fun baseline(vararg entries: String, recorded: String = "2026-09-17"): String =
            """{"recorded": "$recorded", "offenders": [${entries.joinToString(", ") { "\"$it\"" }}]}"""

        fun kept(entries: List<String>, reasons: Map<String, String>): String {
            val offenders = entries.joinToString(", ") { "\"$it\"" }
            val block = reasons.entries.joinToString(", ") { (entry, reason) -> "\"$entry\": \"$reason\"" }
            return """{"recorded": "2026-09-17", "offenders": [$offenders], "kept": {$block}}"""
        }
    }
}
