// V4-93 — a domain class's primary constructor is billed for the SUBSYSTEMS it names.
//
// CLASS. A RATCHET over a recorded baseline, not a threshold. A constructor's parameter count is a
// style metric detekt owns (quality/detekt/detekt.yml LongParameterList ignores defaulted parameters
// and skips @Serializable records that mirror an outside format field by field). What neither detekt
// nor a parameter count sees is coupling: a constructor that names types from seven distinct
// splice.* packages has to know seven parts of the system at once. The recorded numbers live in
// quality/architecture/src/test/resources/constructor-width-baseline.json and are edited BY HAND —
// no run of this law rewrites them, so every movement of the ratchet is a line in a diff a human
// wrote rather than a number a gate quietly re-measured.
//
// SCOPE. Every `.kt` under `<module>/src/main` of every module the BUILD declares
// (KotlinText.kotlinFiles), except composition roots and wiring/mount roots: `Daemon`,
// `ControlPlane`, `ControlServer`, `LaunchService`, `HeadServerFactory`, `ManagedHeadFactory`,
// `DaemonProcess`, and classes whose names end in `Wiring`, `Mount`, `Mounts` or `Assembly`.
// Wiring collaborators together is what those classes are for; billing their width drove them into
// mutable `var`s assigned after construction, where the compiler cannot check them. Domain classes
// keep the subsystem invariant.
//
// DENOMINATOR, FROM THE SOURCE (§24), never a hand list. Every `class` declaration whose NAME is
// followed — before any newline — by the primary-constructor paren: top-level and nested, every
// modifier spelling (`data`, `value`, `sealed`, `inner`, `annotation`, `expect`, `actual`,
// `private`), with optional type parameters, leading annotations and an explicit `constructor`
// keyword. A class added tomorrow is in scope with no edit to this file. The paren must follow the
// class NAME, never merely appear on the line: `class X : Super(a, b)` is a supertype call, and
// admitting it would bill a class for arguments it passes rather than parameters it takes. Two
// guards refuse a vacuous pass: a parse yielding zero constructors FAILS, and a class whose
// constructor text cannot be walked FAILS by name.
//
// PARSE. The paren walk is comment- and string-aware (KotlinText.balancedSpan) because KDoc is
// interleaved BETWEEN parameters all over this tree, and a naive walk either stops at the first `)`
// inside a default value or runs past the constructor. The comma split is top-level, and ANGLE
// BRACKETS ARE NOT BRACKETS: `<` opens a type argument list only when it IMMEDIATELY follows an
// identifier (`Map<`, never `a < b`), and `>` closes one only while a list is open and the
// character is not the tail of `->` or `>=`. Counting every `<`/`>` as depth undercounted eight
// constructors against tree-sitter's own grammar, and undercounting is the direction that hides an
// offender.
//
// ONE WIDTH. SUBSYSTEMS — more than 6 distinct `splice.*` packages named by the parameter TYPES,
// resolved through the file's own single-type import lines. The architectural half: how many parts
// of the system one domain constructor has to know at once.
//
// VIOLATIONS. GROWTH — a domain constructor over the subsystem width that nothing records. WIDENED —
// a recorded one that grew past its entry; without it a baseline is a licence. A shrink passes: an
// entry recorded above the measurement, or naming a class that is gone, is progress and fails
// nothing.
//
// NOT CAUGHT. SECONDARY constructors and factory functions — only the PRIMARY constructor is
// measured. A TYPE NAMED BY AN ALIAS OR A STAR IMPORT resolves to no subsystem and is simply not
// counted; no splice package is star-imported in production today.
package splice.quality

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object ConstructorWidth {
    const val MAX_SUBSYSTEMS = 6

    /** The baseline's name on the test classpath, and the path a violation tells a human to edit. */
    const val BASELINE_RESOURCE = "constructor-width-baseline.json"
    const val BASELINE_PATH = "quality/architecture/src/test/resources/$BASELINE_RESOURCE"

    /** Composition roots and wiring/mount roots assemble the system; their constructor width is the
     *  composition itself, never a domain coupling. */
    private val COMPOSITION_ROOT_NAMES = setOf(
        "Daemon",
        "ControlPlane",
        "ControlServer",
        "LaunchService",
        "HeadServerFactory",
        "ManagedHeadFactory",
        "DaemonProcess",
    )
    private val WIRING_ROOT_SUFFIXES = listOf("Wiring", "Mount", "Mounts", "Assembly")

    fun isCompositionRoot(name: String): Boolean =
        name in COMPOSITION_ROOT_NAMES || WIRING_ROOT_SUFFIXES.any { name.endsWith(it) }

    private val CLASS_DECL = Regex(
        "^[ \\t]*(?:(?:public|internal|private|protected|sealed|data|abstract|open|value|enum|inner|" +
            "annotation|expect|actual)[ \\t]+)*class[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]*" +
            "(?:<[^<>\\n]*>)?[ \\t]*(?:@[A-Za-z_][A-Za-z0-9_.]*(?:\\([^)\\n]*\\))?[ \\t]*)*" +
            "(?:(?:private|protected|internal|public)[ \\t]+)*(?:constructor[ \\t]*)?\\(",
        RegexOption.MULTILINE,
    )

    private val SPLICE_IMPORT = Regex("^import (splice\\.[A-Za-z0-9_.]+)\\.([A-Za-z0-9_]+)\\s*$", RegexOption.MULTILINE)
    private val TYPE_NAME = Regex("\\b([A-Z][A-Za-z0-9_]*)\\b")

    /** A parameter's name and the colon after it. An annotation's `param:` target follows an `@`, never a space. */
    private val PARAM_NAME = Regex("(?:^|\\s)[A-Za-z_][A-Za-z0-9_]*\\s*:(?!:)")

    /** An ISO date, whole — Java's `$` would also match before a trailing newline, so `matches`. */
    private val RECORDED = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** One measured primary constructor. */
    data class Ctor(
        val name: String,
        val rel: String,
        val line: Int,
        val subsystems: List<String>,
    ) {
        /** Baseline identity: the class name plus its file. `Success` and `Nested` repeat often
         *  enough in this tree that the name alone is not an identity, and the file is what makes a
         *  moved class read as a move rather than as a new offender. */
        val id: String get() = "$rel $name"

        /** Why this constructor is over, in the words the baseline's remedy quotes back. */
        fun over(): List<String> =
            if (subsystems.size > MAX_SUBSYSTEMS) {
                listOf(
                    "${subsystems.size} subsystems (max $MAX_SUBSYSTEMS): ${subsystems.joinToString(", ")}",
                )
            } else {
                emptyList()
            }
    }

    /** What one file, or the whole tree, measured — and what made the measurement untrustworthy. */
    data class Census(val constructors: List<Ctor>, val problems: List<String>)

    /** One class declaration's coordinates. */
    data class Site(val rel: String, val line: Int, val name: String)

    /** The number one baseline entry records. */
    data class Entry(val subsystems: Int)

    /** The recorded ratchet. A null entry is one the file spells wrongly: it is a problem already,
     *  and its width is not compared, exactly as the checker skipped an unreadable entry. */
    data class Baseline(val recorded: String, val offenders: Map<String, Entry?>, val problems: List<String>)

    /** Bracket and type-argument depth for [splitParams]. Angles are read Kotlin's way: see PARSE. */
    private class ParamDepth {
        private var brackets = 0
        private var angles = 0

        val atTop: Boolean get() = brackets == 0 && angles == 0

        fun track(body: String, at: Int, ch: Char) {
            when {
                ch in "({[" -> brackets += 1
                ch in ")}]" -> brackets -= 1
                ch == '<' && opens(body, at) -> angles += 1
                ch == '>' && closes(body, at) -> angles -= 1
            }
        }

        /** `Map<` opens a type argument list; `a < b` does not, and `<=` is a comparison. */
        private fun opens(body: String, at: Int): Boolean {
            if (at == 0) return false
            val before = body[at - 1]
            val afterName = before.alnum() || before == '_' || before == '>'
            return afterName && body.getOrNull(at + 1) != '='
        }

        /** A `>` closes one only while a list is open and it is not the tail of `->` or `>=`. */
        private fun closes(body: String, at: Int): Boolean {
            val arrow = at > 0 && body[at - 1] == '-'
            val comparison = body.getOrNull(at + 1) == '='
            return angles > 0 && !arrow && !comparison
        }

        /** Python's `str.isalnum()` over ASCII, which is what the lookbehind above was written as. */
        private fun Char.alnum(): Boolean = this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9'
    }

    /** Split a constructor body on TOP-LEVEL commas, dropping comments.
     *
     *  Top-level is what makes `Map<String, QuotaTracker>` one parameter rather than two, and
     *  dropping comments is what keeps a KDoc sentence containing a comma from minting one. */
    fun splitParams(body: String): List<String> {
        val kinds = KotlinText.kinds(body)
        val depth = ParamDepth()
        val parts = mutableListOf<String>()
        val buf = StringBuilder()
        for (i in body.indices) {
            if (kinds[i] == KotlinText.COMMENT) continue
            val ch = body[i]
            val code = kinds[i] == KotlinText.CODE
            if (code) depth.track(body, i, ch)
            val separates = code && ch == ',' && depth.atTop
            if (separates) {
                parts += buf.toString()
                buf.setLength(0)
            } else {
                buf.append(ch)
            }
        }
        if (buf.isNotEmpty()) parts += buf.toString()
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** One declaration's subsystem width, or null when the parens hold no parameter at all (`class X()`). */
    private fun measured(site: Site, body: String, imports: Map<String, String>): Ctor? {
        val params = splitParams(body)
        if (params.isEmpty()) return null
        val subsystems = params
            .flatMap { param -> TYPE_NAME.findAll(typeOf(param)).map { it.groupValues[1] }.toList() }
            .mapNotNull { imports[it] }
            .distinct()
            .sorted()
        return Ctor(site.name, site.rel, site.line, subsystems)
    }

    /** The type [param] declares, without its annotations, its name and its default: a `Factory.make()` default is a
     *  call the constructor makes, not a part of the system its callers have to hand it. */
    private fun typeOf(param: String): String {
        val code = KotlinText.blankCommentsAndStrings(param)
        val name = checkNotNull(PARAM_NAME.find(code)) { "a constructor parameter without a type: $param" }
        return code.substring(name.range.last + 1).substringBefore('=')
    }

    /** Every domain primary constructor in one file, and the declarations whose parens do not close. */
    fun measureFile(rel: String, text: String): Census {
        val imports = SPLICE_IMPORT.findAll(text).associate { it.groupValues[2] to it.groupValues[1] }
        val found = mutableListOf<Ctor>()
        val problems = mutableListOf<String>()
        for (match in CLASS_DECL.findAll(text)) {
            val at = match.range.first
            val name = match.groupValues[1]
            if (isCompositionRoot(name)) continue
            val site = Site(rel, KotlinText.lineOf(text, at), name)
            val span = KotlinText.balancedSpan(text, at + match.value.length - 1, '(', ')')
            if (span == null) {
                problems += "$rel:${site.line}: ${site.name}'s primary constructor could not be walked — " +
                    "no width from this run can be trusted"
            } else {
                val ctor = measured(site, text.substring(span.bodyStart, span.closerAt), imports)
                if (ctor != null) found += ctor
            }
        }
        return Census(found, problems)
    }

    /** The whole tree, named relative to [root]. An empty parse REFUSES rather than passing. */
    fun collect(files: List<File>, root: File): Census {
        val constructors = mutableListOf<Ctor>()
        val problems = mutableListOf<String>()
        for (file in files) {
            val measured = measureFile(file.relativeTo(root).invariantSeparatorsPath, file.readText())
            constructors += measured.constructors
            problems += measured.problems
        }
        if (constructors.isEmpty()) {
            problems += "parsed 0 domain primary constructors under the project map's src/main trees — refusing to " +
                "pass vacuously, because a green over an empty denominator is what this wall exists to prevent"
        }
        return Census(constructors, problems)
    }

    /** Widest first, then by identity — the order the report prints. */
    fun offendersOf(constructors: List<Ctor>): List<Ctor> = constructors
        .filter { it.over().isNotEmpty() }
        .sortedWith(compareByDescending<Ctor> { it.subsystems.size }.thenBy { it.id })

    /** The baseline document, or the reason it cannot be graded against. */
    private fun parsed(text: String?): Pair<JsonObject?, String?> {
        if (text == null) {
            return null to "$BASELINE_PATH: missing — the ratchet has no baseline to grade against. " +
                "Write one entry per constructor already over a width, by hand."
        }
        return try {
            Json.parseToJsonElement(text).jsonObject to null
        } catch (unreadable: IllegalArgumentException) {
            null to "$BASELINE_PATH: is not valid JSON ($unreadable) — a baseline nobody can parse grades nothing"
        }
    }

    /** `{ "subsystems": <int> }`, or null when the entry records no number. */
    private fun entryOf(element: JsonElement): Entry? {
        val fields = element as? JsonObject ?: return null
        val subsystems = (fields["subsystems"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
        return if (subsystems == null) null else Entry(subsystems)
    }

    fun readBaseline(text: String?): Baseline {
        val (document, unreadable) = parsed(text)
        if (document == null) return Baseline("", emptyMap(), listOfNotNull(unreadable))
        val recorded = (document["recorded"] as? JsonPrimitive)?.content.orEmpty()
        val problems = mutableListOf<String>()
        if (!RECORDED.matches(recorded)) {
            problems += "$BASELINE_PATH: `recorded` is ${KotlinText.pyRepr(recorded)} — every baseline carries " +
                "the ISO date it was measured; an undated baseline is how the next regression hides."
        }
        val offenders = document["offenders"] as? JsonObject
        if (offenders == null) {
            problems += "$BASELINE_PATH: `offenders` must be an object keyed '<file> <ClassName>'"
            return Baseline(recorded, emptyMap(), problems)
        }
        val entries = linkedMapOf<String, Entry?>()
        for ((key, value) in offenders) {
            val entry = entryOf(value)
            if (entry == null) {
                problems += "$BASELINE_PATH: entry ${KotlinText.pyRepr(key)} must carry an integer `subsystems` — " +
                    "an entry with no measured number records nothing and can neither grow nor shrink"
            }
            entries[key] = entry
        }
        return Baseline(recorded, entries, problems)
    }

    /** A constructor over the subsystem width that nothing records. */
    private fun growth(offender: Ctor): String =
        "GROWTH: ${offender.rel}:${offender.line} ${offender.name} spans more subsystems than the domain width " +
            "and nothing records it — ${offender.over().joinToString("; ")}. Take the coupling apart, or add " +
            "`${KotlinText.pyRepr(offender.id)}: { \"subsystems\": ${offender.subsystems.size} }` to " +
            "$BASELINE_PATH by hand — a diff saying the tree got more coupled."

    /** A recorded offender that grew past its entry: WIDER is a regression. Narrower passes. */
    private fun moved(offender: Ctor, was: Entry): String? {
        if (offender.subsystems.size <= was.subsystems) return null
        return "WIDENED: ${offender.rel}:${offender.line} ${offender.name} grew past its recorded width — " +
            "subsystems ${was.subsystems} -> ${offender.subsystems.size}. A recorded offender is DEBT, not " +
            "permission to keep adding dependencies."
    }

    /** The GATE: growth and widening over [baseline]. Nested namesakes in one file share an identity, and the widest
     *  of them is the one graded. */
    fun ratchet(census: Census, baseline: Baseline): List<String> {
        val offenders = offendersOf(census.constructors).groupBy { it.id }
            .mapValues { (_, widestFirst) -> widestFirst.first() }
        val problems = (census.problems + baseline.problems).toMutableList()
        for (key in offenders.keys.sorted()) {
            val offender = offenders.getValue(key)
            if (key !in baseline.offenders) {
                problems += growth(offender)
            } else {
                val was = baseline.offenders[key]
                val regression = if (was == null) null else moved(offender, was)
                if (regression != null) problems += regression
            }
        }
        return problems
    }

    /** The shipped baseline, read off the test classpath. */
    fun baselineText(): String? =
        ConstructorWidth::class.java.getResourceAsStream("/$BASELINE_RESOURCE")?.use { it.readBytes().decodeToString() }
}

class ConstructorWidthLawTest {
    private val map = ProjectMap.fromSystemProperties()

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `every domain constructor's subsystem width is at or under its recorded ratchet - V4-93`() {
        val files = KotlinText.kotlinFiles(map)
        assertTrue(files.size > 10) {
            "the map yielded ${files.size} production file(s) — the walk is broken, and a law that reads no " +
                "files passes vacuously."
        }
        val census = ConstructorWidth.collect(files, map.root)
        assertTrue(census.constructors.size > 200) {
            "measured ${census.constructors.size} domain primary constructor(s) — the parse has lost the tree."
        }
        val problems = ConstructorWidth.ratchet(census, ConstructorWidth.readBaseline(ConstructorWidth.baselineText()))
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "CONSTRUCTOR WIDTH (V4-93) violated:\n  - ")
        }
    }

    /** §24: CLASS_DECL is a REGEX, and a regex census cannot cross-check itself — a class it cannot
     *  see is a constructor this law never measures and never reports, which reads as a green. The
     *  denominator is taken a SECOND time from the Kotlin compiler frontend this module already
     *  depends on, and a vacuous agreement at zero is refused. `measured` drops a match whose
     *  parameter list is empty, so the AST side counts classes with a NON-EMPTY primary constructor
     *  — the same subset, taken a different way, with the same composition roots left out. */
    @Test
    fun `the text census equals Konsist's independent AST census - V4-93`() {
        val ast = map.modules
            .filter { module -> map.mainSources(module).isDirectory }
            .sumOf { module ->
                LawScopes.main(map, module)
                    .classes(includeNested = true)
                    .count { declaration ->
                        declaration.primaryConstructor?.parameters?.isNotEmpty() == true &&
                            !ConstructorWidth.isCompositionRoot(declaration.name)
                    }
            }
        assertTrue(ast > 0) { "the AST census found ZERO primary constructors — refusing a vacuous agreement" }
        assertEquals(
            ast,
            ConstructorWidth.collect(KotlinText.kotlinFiles(map), map.root).constructors.size,
            "the regex census and Konsist's AST census disagree — one of the two is wrong, and a " +
                "denominator nobody can reproduce is not a denominator",
        )
    }

    /** The synthetic tree the red proofs write into: one production file per arm, plus the baseline
     *  resource handed in as text so every baseline shape is provable without touching the real one. */
    private class Tree(val root: File) {
        private val synthetic = ProjectMap.parse(root, ":app=app;:core=core", setOf("build"))

        fun write(vararg sources: Pair<String, String>) {
            File(root, "app/src/main/kotlin").deleteRecursively()
            for ((rel, text) in sources) {
                File(root, "app/src/main/kotlin/$rel").apply { parentFile.mkdirs() }.writeText(text)
            }
        }

        fun census() = ConstructorWidth.collect(KotlinText.kotlinFiles(synthetic), root)

        fun ratchet(baseline: String) = ConstructorWidth.ratchet(census(), ConstructorWidth.readBaseline(baseline))
    }

    @Test
    fun `the subsystem width is the boundary, and a bare class is out of the denominator - V4-93`(
        @TempDir root: File,
    ) {
        with(Tree(root)) {
            write("Wide.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS))
            assertEquals(emptyList<String>(), ratchet(baseline()), "6 subsystems are AT the limit")

            // THE BORING CASE: one constructor, one parameter, and the count must come out at one.
            write("Fixture.kt" to "package splice.selftest\n\npublic class SelftestOne(val p0: Int)\n")
            assertEquals(emptyList<String>(), ratchet(baseline()), "the one-item tree grades green")
            assertEquals(1, census().constructors.size)

            // A class with NO primary constructor is out of the denominator, not an offender — so a
            // tree holding only those refuses rather than reporting a clean sweep.
            write(
                "Fixture.kt" to "package splice.selftest\n\npublic class SelftestNoCtor\n" +
                    "public object SelftestObject\n",
            )
            assertHit(ratchet(baseline()), "vacuously") { "a tree with no constructors must REFUSE" }
            assertHit(Tree(File(root, "empty")).ratchet(baseline()), "vacuously") { "an empty tree must REFUSE" }
        }
    }

    @Test
    fun `the law can actually fail - growth past the subsystem width - V4-93`(@TempDir root: File) {
        with(Tree(root)) {
            write("Wide.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS + 1))
            val hits = ratchet(baseline())
            assertHit(hits, "GROWTH", "SelftestWide7", "subsystems (max 6)") { "7 subsystems must be RED by name" }
            assertEquals(ConstructorWidth.MAX_SUBSYSTEMS + 1, census().constructors.single().subsystems.size, "exact")

            // ...and the same tree with the offender RECORDED at its measured width holds.
            assertEquals(
                emptyList<String>(),
                ratchet(baseline("\"$WIDE_REL SelftestWide7\": { \"subsystems\": 7 }")),
                "a RECORDED offender at its measured width is not growth",
            )

            // Nested namesakes share one identity, and the narrower must not stand in for the wider.
            val width = ConstructorWidth.MAX_SUBSYSTEMS + 1
            write("Wide.kt" to namesakes(width + 2, width))
            val held = ratchet(baseline("\"$WIDE_REL Inner\": { \"subsystems\": $width }"))
            assertHit(held, "WIDENED", "Inner", "$width -> ${width + 2}") { "the widest namesake is the one graded" }
        }
    }

    @Test
    fun `the law can actually fail - a recorded offender that moved - V4-93`(@TempDir root: File) {
        with(Tree(root)) {
            write("Wide.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS + 3))
            assertHit(
                ratchet(baseline("\"$WIDE_REL SelftestWide9\": { \"subsystems\": 7 }")),
                "WIDENED",
                "SelftestWide9",
            ) { "a recorded offender that grew past its entry must be RED" }

            // A SHRINK passes: an entry above the measurement, or naming a class that is gone, is progress.
            write("Wide.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS + 1))
            assertEquals(
                emptyList<String>(),
                ratchet(baseline("\"$WIDE_REL SelftestWide7\": { \"subsystems\": 99 }")),
                "an entry recorded above the measured width passes",
            )
            write("Fixture.kt" to "package splice.selftest\n\npublic class SelftestOne(val p0: Int)\n")
            assertEquals(
                emptyList<String>(),
                ratchet(baseline("\"app/src/main/kotlin/Gone.kt WasWideOnce\": { \"subsystems\": 20 }")),
                "an entry naming a constructor that is gone passes",
            )
        }
    }

    @Test
    fun `the law can actually fail - an unreadable baseline - V4-93`(@TempDir root: File) {
        with(Tree(root)) {
            write("Wide.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS))
            assertHit(ratchet(baseline(recorded = "")), "recorded") { "an undated baseline is a hard error" }
            assertHit(ConstructorWidth.readBaseline(null).problems, "missing") { "a missing baseline refuses" }
            assertHit(ConstructorWidth.readBaseline("{").problems, "not valid JSON") { "unparsable baseline refuses" }
            assertHit(
                ConstructorWidth.readBaseline("{\"recorded\": \"2026-09-21\", \"offenders\": []}").problems,
                "must be an object keyed",
            ) { "an offenders list is not an offenders map" }
            assertHit(
                ConstructorWidth.readBaseline(baseline("\"a b\": { \"subsystems\": \"7\" }")).problems,
                "must carry an integer",
            ) { "an entry with no measured number records nothing" }
        }
    }

    @Test
    fun `composition roots and wiring or mount roots are out of scope - V4-93`(@TempDir root: File) {
        with(Tree(root)) {
            val roots = listOf(
                "Daemon",
                "ControlPlane",
                "ControlServer",
                "LaunchService",
                "HeadServerFactory",
                "ManagedHeadFactory",
                "DaemonProcess",
                "ControlLaunchWiring",
                "ModsMount",
                "StandaloneMounts",
                "ProviderAssembly",
            )
            val sources = roots.mapIndexed { index, name ->
                "Root$index.kt" to wideClass(name, ConstructorWidth.MAX_SUBSYSTEMS + 3)
            } + ("Domain.kt" to subsystems(ConstructorWidth.MAX_SUBSYSTEMS))
            write(*sources.toTypedArray())
            val measured = census()
            assertEquals(emptyList<String>(), measured.problems, "every root parses")
            assertEquals(1, measured.constructors.size, "only the domain class is in the census")
            assertEquals(emptyList<String>(), ratchet(baseline()), "a wide composition root is never billed")
        }
    }

    @Test
    fun `the parse survives interleaved KDoc, generics and lambda defaults - V4-93`(@TempDir root: File) {
        with(Tree(root)) {
            write("Fixture.kt" to KDOC_SOURCE)
            val census = census()
            assertEquals(emptyList<String>(), census.problems, "the constructor must parse")
            val kdoc = census.constructors.single { it.name == "SelftestKdoc" }
            assertEquals(listOf("splice.sub0"), kdoc.subsystems)
            assertEquals(emptyList<String>(), ratchet(baseline()), "one subsystem is not a width")

            // Only a parameter's type is billed, its type arguments with it: not an annotation, a string or a default.
            write("Fixture.kt" to TYPES_ONLY_SOURCE)
            assertEquals(listOf("splice.sub0", "splice.sub1"), census().constructors.single().subsystems)

            // A supertype call is not a primary constructor: admitting it would bill a class for the
            // arguments it passes rather than the parameters it takes.
            write("Fixture.kt" to "package splice.selftest\n\npublic class SelftestSub : Base(1, 2, 3)\n")
            assertHit(ratchet(baseline()), "vacuously") { "`class X : Super(...)` is not a primary constructor" }
        }
    }

    private companion object {
        const val WIDE_REL = "app/src/main/kotlin/Wide.kt"

        /** A baseline document with [entries] spelled the way the resource spells them. */
        fun baseline(entries: String = "", recorded: String = "2026-12-19"): String =
            "{\n  \"recorded\": \"$recorded\",\n  \"offenders\": {$entries}\n}\n"

        /** `n` parameters whose types resolve to `n` distinct splice subsystems. */
        fun subsystems(n: Int): String = wideClass("SelftestWide$n", n)

        /** A named class whose primary constructor is [n] parameters from [n] distinct splice subsystems. */
        fun wideClass(name: String, n: Int): String {
            val imports = (0 until n).joinToString("\n") { "import splice.sub$it.Type$it" }
            val body = (0 until n).joinToString(",\n") { "    val p$it: Type$it" }
            return "package splice.selftest\n\n$imports\n\npublic class $name(\n$body,\n)\n"
        }

        /** Two outer classes in one file, each with an `Inner` of its own width. */
        fun namesakes(first: Int, second: Int): String {
            val imports = (0 until first).joinToString("\n") { "import splice.sub$it.Type$it" }
            val inner = { n: Int -> "    class Inner(" + (0 until n).joinToString { "val p$it: Type$it" } + ")" }
            return "package splice.selftest\n\n$imports\n\n" +
                "class A {\n${inner(first)}\n}\n\nclass B {\n${inner(second)}\n}\n"
        }

        const val TYPES_ONLY_SOURCE = """package splice.selftest

import splice.sub0.Type0
import splice.sub1.Type1
import splice.sub2.Factory
import splice.sub3.Marker
import splice.sub4.Quoted

public class SelftestTypes(
    @param:Marker(Factory::class) val a: Map<String, Type0> = Factory.make(),
    private val b: (Type1) -> Unit = { Factory.take(it) },
    val c: String = "Quoted",
)
"""
        const val KDOC_SOURCE = """package splice.selftest

import splice.sub0.Type0

public data class SelftestKdoc(
    val a: Type0,
    /** A KDoc, with a comma and a ) in it, between parameters. */
    val b: Map<String, Int> = mapOf("x" to 1),
    val c: Int = 0,
    val d: (Int) -> Int = { it + 1 },
)
"""
    }
}
