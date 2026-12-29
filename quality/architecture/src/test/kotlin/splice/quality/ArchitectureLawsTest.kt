// NEW: Konsist architecture laws (P1-KONSIST) — ring 3 of the enforcement stack.
// These arm as code lands: an empty scope passes vacuously, a violation fails :quality-architecture:test.
// Grow this file as modules land; every new law lands with its red/green proof in the commit message.
package splice.quality

import com.lemonappdev.konsist.api.verify.assertTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue as junitAssertTrue

/** DR-165: every module that ACTUALLY ships production Kotlin, read off the tree. This is the
 *  denominator the coverage laws use — the module-direction law already derives its own from
 *  the build, so no coverage law trusts a hand-authored list.
 *
 *  P0: the modules come from the PROJECT MAP and their sources from the directory the map gives,
 *  not from the root's immediate child directories. The old walk could only ever see a module that
 *  is a direct child of the Gradle root, so a module under integrations/providers/ would drop out of the
 *  denominator and stop being graded with nothing going red. */
private fun productionModules(map: ProjectMap): Set<String> =
    map.modules
        .filter { module ->
            val main = map.mainSources(module)
            main.isDirectory && main.walkTopDown().any { it.isFile && it.extension == "kt" }
        }
        .toSet()

/** DR-165: the request-byte contract of one *RequestBuilder module, read from its directory, so the test below can
 *  hand it a synthetic one: every live builder module complies, and the tree alone cannot red it. */
private object RequestGoldens {
    private val FIXTURE_READ = Regex("\\bval\\s+(\\w+)\\s*=[^\\n]*\\bgetResource\\s*\\(")
    private val FIXTURE_PATH = Regex("\\s*\"/contract/([^\"]+)\\.json\"")
    private val TEMPLATE = Regex("\\$\\{?(\\w+)\\}?")
    private val LITERAL = Regex("\\s*\"([^\"$]+)\"")

    /** The module's verdict, or null when every fixture it ships is compared by a test. */
    fun violation(module: String, dir: File): String? {
        val fixtures = File(dir, "src/test/resources/contract").listFiles { f -> f.extension == "json" }.orEmpty()
            .map { it.nameWithoutExtension }.sorted()
        val pinned = File(dir, "src/test/kotlin").walkTopDown()
            .filter { it.isFile && it.name.endsWith("ContractTest.kt") }
            .flatMap { compared(it.readText()) }.toSet()
        val unread = fixtures - pinned
        return when {
            fixtures.isEmpty() -> "$module ships a *RequestBuilder but no src/test/resources/contract/<name>.json"
            unread.isEmpty() -> null
            else ->
                "$module has contract fixture(s) ${unread.joinToString()} that no *ContractTest.kt compares: no " +
                    "@Test there reads /contract/<name>.json and passes its bytes to assertArrayEquals — a golden " +
                    "nothing compares against pins nothing"
        }
    }

    /** The fixtures whose bytes a test in [source] compares, itself or through a helper it names them to. */
    private fun compared(source: String): List<String> {
        val scopes = KotlinScopes(source)
        return FIXTURE_READ.findAll(scopes.code).flatMap { read ->
            val asserted = Regex("\\bassertArrayEquals\\s*\\(\\s*${read.groupValues[1]}\\.readBytes\\(\\)")
            val function = scopes.functionAt(read.range.first)
                ?.takeIf { asserted.containsMatchIn(scopes.text(it.body)) }
            val fixture = FIXTURE_PATH.matchAt(source, read.range.last + 1)?.groupValues?.get(1)
            if (function == null || fixture == null) emptyList() else namesOf(scopes, source, function, fixture)
        }.toList()
    }

    /** What `/contract/$name.json` names when [function] runs: itself in a test, the callers' literals in a helper. */
    private fun namesOf(
        scopes: KotlinScopes,
        source: String,
        function: KotlinScopes.Header,
        fixture: String,
    ): List<String> {
        val parameter = TEMPLATE.matchEntire(fixture)?.groupValues?.get(1)
        if (parameter == null) return listOf(fixture).filter { isTest(function) }
        return Regex("\\b${function.name}\\s*\\(").findAll(scopes.code)
            .filter { call -> scopes.functionAt(call.range.first)?.let(::isTest) == true }
            .mapNotNull { scopes.arguments(it.range.last).getOrNull(function.params.indexOf(parameter)) }
            .mapNotNull { LITERAL.matchAt(source, it.first)?.groupValues?.get(1) }.toList()
    }

    private fun isTest(function: KotlinScopes.Header): Boolean = "@Test" in function.annotations
}

/** HD-9 (#924 capstone): the files allowed to directly construct
 *  [splice.dialect.anthropic.PassthroughQuirks]. A quirks profile is one provider's wire
 *  deformation set (Kimi's adaptive-thinking map, Muse's tool-name cap); letting any file build
 *  one lets provider identity leak into whichever module happens to need a header tweak. Only the
 *  class's own module and the code that assembles a head's provider may build one. Tests are
 *  exempt by construction — the walk below reads only `src/main`.
 *
 *  STALE POINTER CORRECTED: the row's own briefing named `Daemon.kt` as the head-assembly entry
 *  point. Daemon.kt never constructs a PassthroughQuirks — it delegates entirely to
 *  `ManagedHeadFactory` -> `ProviderAssembly`. Measured 2026-09-20
 *  (`grep -rn "PassthroughQuirks(" gateway/PROJECT/src/main` over every module): the three live
 *  call sites are `app/.../provider/PassthroughArm.kt` (client + unregistered API-key heads),
 *  `app/.../provider/MusePassthroughArm.kt` (Muse's tool-name-cap profile) and
 *  `integrations/providers/kimi/.../KimiQuirks.kt` (Kimi's own deformation set) — the head-assembly provider
 *  package, plus the one provider module that builds its own profile rather than taking the
 *  neutral one. */
private val PASSTHROUGH_QUIRKS_ALLOWED_SITES = mapOf(
    ":integrations-dialects-anthropic" to "src/main/", // the class's own module
    ":app" to "src/main/kotlin/splice/app/provider/", // head assembly: ProviderAssembly + its arms
    ":integrations-providers-kimi" to "src/main/", // Kimi's own deformation profile (KimiQuirks.kt)
)

/** P0: the allowed sites as root-relative path prefixes, resolved through the project map — the
 *  module's IDENTITY is what carries the allowance, so a module that moves keeps it without an
 *  edit here, and a module the build drops fails by name instead of quietly widening the law. */
private fun passthroughQuirksAllowedPrefixes(map: ProjectMap): List<String> =
    PASSTHROUGH_QUIRKS_ALLOWED_SITES.map { (module, inModule) -> "${map.relativeDir(module)}/$inModule" }

/** HD-9: one file's PassthroughQuirks-construction violations, as violation lines. PURE so it can
 *  be proven against synthetic input — the live tree is clean today, so a silently-deleted matcher
 *  would look identical to a passing law. A construction is a call, spaced or not: the declaring
 *  `class PassthroughQuirks(` is none, and neither are the words in a comment or a string. */
private fun passthroughQuirksConstructionViolations(
    path: String,
    text: String,
    allowedPrefixes: List<String>,
): List<String> {
    if (allowedPrefixes.any { path.startsWith(it) }) return emptyList()
    val code = KotlinText.blankCommentsAndStrings(text)
    return Regex("(?<!\\bclass\\s{1,9})\\bPassthroughQuirks[ \\t]*\\(").findAll(code).map { call ->
        "$path:${KotlinText.lineOf(code, call.range.first)} constructs PassthroughQuirks outside its allowed sites " +
            "(${allowedPrefixes.joinToString()}) — a provider's deformation " +
            "profile belongs to the module that owns the provider or to head assembly, not to " +
            "whichever file happens to need it."
    }.toList()
}

/** HD-9 (#924 capstone): every production file under `src/main`, across every module that ships
 *  one — the SOURCE-derived denominator [passthroughQuirksConstructionViolations] is graded
 *  against, reusing [productionModules] rather than a hand list for the same DR-165 reason. */
private fun allProductionFiles(map: ProjectMap): List<File> =
    productionModules(map).sorted().flatMap { module ->
        map.mainSources(module).walkTopDown().filter { it.isFile && it.extension == "kt" }
    }

/** HD-9: the dialect modules — [productionModules] filtered to the `:dialects-*` adapters. P0: the
 *  filter is on the module's Gradle PATH, which survives the module moving into integrations/dialects/. */
private fun dialectModules(map: ProjectMap): Set<String> =
    productionModules(map).filter { it.startsWith(":integrations-dialects-") }.toSet()

/** HD-9 (#924 capstone): dialects adapt ONE wire format; [splice.core.topology] is the
 *  operator-facing head/provider registry (TOML parsing, quirks-config overlays), and a dialect
 *  that imports it can react to raw operator config directly instead of the typed request it is
 *  handed — the same layering violation `core stays framework-free` guards one level up, applied
 *  to the boundary directly above it. PURE for the same synthetic-proof reason as the
 *  construction guard above. */
private fun topologyImportViolations(path: String, text: String): List<String> {
    val violations = mutableListOf<String>()
    text.lineSequence().forEachIndexed { index, line ->
        val trimmed = line.trim()
        if (!trimmed.startsWith("import ")) return@forEachIndexed
        val imported = trimmed.removePrefix("import ").trim().removeSuffix(";")
        if (imported == "splice.core.topology" || imported.startsWith("splice.core.topology.")) {
            violations += "$path:${index + 1} imports $imported — dialects adapt one wire format and " +
                "must not read topology/operator config directly; take what you need as a typed " +
                "parameter instead."
        }
    }
    return violations
}

class ArchitectureLawsTest {

    // P0: the module set and every module's directory come from the BUILD, through one channel
    // that fails by name when it is absent — see ProjectMap.kt.
    private val map = ProjectMap.fromSystemProperties()

    // Konsist resolves scopeFromDirectory RELATIVE to the Gradle root it detects;
    // absolute paths get prefixed and blow up (caught in this law's first red/green).
    // P0: the directory is the map's, so the relative path stays correct for a module that is not
    // a direct child of the root. The parse is the suite's one parse of the module (LawScopes).
    private fun mainScope(module: String) = LawScopes.main(map, module)

    // DR-165: the live tree cannot red either half (every builder module ships both), so the verdict reads a
    // synthetic module.
    @Test
    fun `the contract-coverage guard reports a missing fixture or a missing consumer - DR-165`(@TempDir dir: File) {
        val fixture = File(dir, "src/test/resources/contract/x.json").apply { parentFile.mkdirs() }
        val consumer = File(dir, "src/test/kotlin/XContractTest.kt").apply { parentFile.mkdirs() }
        val golden = "        val golden = requireNotNull(javaClass.getResource(\"/contract/x.json\"))\n"
        val compare = "        assertArrayEquals(golden.readBytes(), bytes())\n"
        val test = { body: String -> "class XContractTest {\n    @Test\n    fun pins() {\n$body    }\n}\n" }
        val helper = "class XContractTest {\n    @Test\n    fun pins() { pinned(\"x\") }\n" +
            "    private fun pinned(name: String) {\n" + golden.replace("/x.json", "/\$name.json") + compare +
            "    }\n}\n"

        consumer.writeText(test(golden + compare))
        assertNotNull(RequestGoldens.violation(":dialect-x", dir), "a module with no fixture")
        fixture.writeText("{}")
        for (reader in listOf(test(golden + compare), helper)) {
            consumer.writeText(reader)
            assertEquals(null, RequestGoldens.violation(":dialect-x", dir), reader)
        }
        // The file name is no reader, and neither is a read that nothing compares or that no test runs.
        val strays = listOf(
            "class XContractTest",
            test(""),
            test(golden),
            test(golden + compare).replace("    @Test\n", ""),
            test(golden + compare).replace("/x.json", "/y.json"),
            helper.replace("pinned(\"x\")", "pinned(\"y\")"),
            test(golden + compare).lines().joinToString("\n") { "// $it" },
        )
        for (stray in strays) {
            consumer.writeText(stray)
            assertNotNull(RequestGoldens.violation(":dialect-x", dir), stray)
        }
        consumer.writeText(test(golden + compare))
        File(fixture.parentFile, "stray.json").writeText("{}")
        assertEquals(true, RequestGoldens.violation(":dialect-x", dir)?.contains("fixture(s) stray that"))
    }

    @Test
    fun `core stays framework-free - no ktor imports in core`() {
        val dir = map.mainSources(":core")
        if (!dir.exists()) return
        mainScope(":core").imports.assertTrue { !it.name.startsWith("io.ktor") }
    }

    @Test
    fun `core wire types are serializable`() {
        val dir = map.mainSources(":core")
        if (!dir.exists()) return
        mainScope(":core")
            .classes()
            .filter { it.resideInPackage("..wire..") }
            .assertTrue { cls -> cls.annotations.any { it.name.endsWith("Serializable") } }
    }

    // C3 coverage-by-law (#924 Phase 1): the request-byte contract is not opt-in. Every module that
    // ships a *RequestBuilder must also ship at least one contract/<name>.json golden — so a new
    // dialect arrives WITH its exact-request-bytes fixture (the stream_options / gzip incident class
    // becomes a failing unit test) rather than un-pinned. The receipt-binding half (a changed golden
    // must match a live-200 receipt) activates on traffic; see docs/architecture/request-byte-contracts.md.
    // DR-165: the builder modules come from the SOURCE TREE, not from a hand-written list. Derived
    // from the allowlist, this law could be switched off for a whole dialect by deleting one string
    // — codex-splice's mutant removed dialect-openai-responses and the suite stayed green 16/16,
    // so that module's request bytes went unpinned while the law still reported coverage.
    //
    // It also requires a live CONSUMER of each fixture, not only the fixture: a contract/<name>.json that no
    // *ContractTest compares is a golden nothing compares against — the same fail-open one layer down,
    // and the reason a fixture alone was never the guarantee this law claims to give.
    @Test
    fun `every RequestBuilder module ships a request-byte contract fixture and a test that reads it`() {
        val builderModules = productionModules(map).filter { module ->
            val mainDir = map.mainSources(module)
            mainDir.isDirectory && mainDir.walkTopDown().any { it.isFile && it.name.endsWith("RequestBuilder.kt") }
        }
        junitAssertTrue(
            builderModules.isNotEmpty(),
            "expected at least one *RequestBuilder module — did the module layout change?",
        )
        val violations = builderModules.mapNotNull { module -> RequestGoldens.violation(module, map.dir(module)) }
        junitAssertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "REQUEST-BYTE CONTRACT COVERAGE (#924 Phase 1, DR-165) violated:\n  - ",
                postfix = "\nSee docs/architecture/request-byte-contracts.md.",
            )
        }
    }

    // HD-9 (#924 capstone): PassthroughQuirks is a provider's deformation profile; only the class's
    // own module and the code that assembles a head's provider may build one. See
    // PASSTHROUGH_QUIRKS_ALLOWED_SITES for the pointer correction — the briefing said
    // "Daemon.kt"; Daemon.kt never constructs one.
    @Test
    fun `PassthroughQuirks is constructed only by its module or head assembly - HD-9`() {
        val files = allProductionFiles(map)
        junitAssertTrue(files.size > 10) {
            "the tree yielded ${files.size} production file(s) — the walk is broken, and a law that " +
                "reads no files passes vacuously."
        }
        val allowedPrefixes = passthroughQuirksAllowedPrefixes(map)
        val violations = files.sortedBy { it.path }.flatMap { file ->
            passthroughQuirksConstructionViolations(
                file.relativeTo(map.root).path,
                file.readText(),
                allowedPrefixes,
            )
        }
        junitAssertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "PASSTHROUGH-QUIRKS CONSTRUCTION (HD-9) violated:\n  - ",
            )
        }
    }

    // HD-9: the live tree is clean, so the construction guard is fed synthetic files. The paths are
    // spelled through the map, exactly like the prefixes they are graded against.
    @Test
    fun `the PassthroughQuirks construction guard reports a construction outside the allowed sites - HD-9`() {
        val allowedPrefixes = passthroughQuirksAllowedPrefixes(map)
        val ownModule = map.relativeDir(":integrations-dialects-anthropic")
        val headAssembly = map.relativeDir(":app")
        val headModule = map.relativeDir(":features-turns")
        assertEquals(
            emptyList<String>(),
            passthroughQuirksConstructionViolations(
                "$ownModule/src/main/kotlin/splice/dialect/passthrough/PassthroughQuirks.kt",
                "public data class PassthroughQuirks(\n    val providerTag: String,\n)\n",
                allowedPrefixes,
            ),
        )
        assertEquals(
            emptyList<String>(),
            passthroughQuirksConstructionViolations(
                "$headAssembly/src/main/kotlin/splice/app/provider/PassthroughArm.kt",
                "val q = PassthroughQuirks(providerTag = key)\n",
                allowedPrefixes,
            ),
        )
        val path = "$headModule/src/main/kotlin/splice/head/HeadServer.kt"
        val violations = passthroughQuirksConstructionViolations(
            path,
            "package splice.head\nval q = PassthroughQuirks(providerTag = \"x\")\n",
            allowedPrefixes,
        )
        assertEquals(1, violations.size)
        junitAssertTrue(violations.single().startsWith("$path:2 "), violations.single())
        val spaced = "package splice.head\nval q = PassthroughQuirks (providerTag = key)\n"
        assertEquals(1, passthroughQuirksConstructionViolations(path, spaced, allowedPrefixes).size, spaced)
        val words = "package splice.head\n// PassthroughQuirks(x)\nval said = \"PassthroughQuirks(x)\"\n"
        assertEquals(emptyList<String>(), passthroughQuirksConstructionViolations(path, words, allowedPrefixes), words)
    }

    // HD-9 (#924 capstone): dialects speak wire format; they do not read topology/operator config.
    @Test
    fun `no dialect main file imports the topology package - HD-9`() {
        val modules = dialectModules(map)
        junitAssertTrue(modules.size >= 3) {
            "found ${modules.size} dialect module(s) — the walk is broken, and a law that reads no " +
                "dialect modules passes vacuously."
        }
        val files = modules.sorted().flatMap { module ->
            map.mainSources(module).walkTopDown().filter { it.isFile && it.extension == "kt" }
        }
        val violations = files.sortedBy { it.path }.flatMap { file ->
            topologyImportViolations(file.relativeTo(map.root).path, file.readText())
        }
        junitAssertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "DIALECT TOPOLOGY IMPORT (HD-9) violated:\n  - ",
            )
        }
    }

    // HD-9: the live tree is clean, so the import guard is fed synthetic files.
    @Test
    fun `the dialect topology import guard reports member and bare package imports - HD-9`() {
        assertEquals(
            emptyList<String>(),
            topologyImportViolations("x/Y.kt", "package x\nimport splice.core.util.LogSink\n"),
        )
        listOf("splice.core.topology.AuthKind", "splice.core.topology").forEach { imported ->
            val violations = topologyImportViolations("x/Y.kt", "package x\nimport $imported\n")
            assertEquals(1, violations.size, imported)
            junitAssertTrue(violations.single().startsWith("x/Y.kt:2 imports $imported "), violations.single())
        }
    }
}
