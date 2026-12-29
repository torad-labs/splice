// NEW: Konsist module-law arms (V4-91), split out of ArchitectureLawsTest to clear detekt LargeClass.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Every dialect module — what :daemon-head is allowed to know about, and what a provider picks from. */
private val DIALECTS = setOf(
    ":integrations-dialects-anthropic",
    ":integrations-dialects-openai-responses",
    ":integrations-dialects-openai-chat",
)

/** What a module's TEST configurations may depend on beyond what gradle/module-law.txt allows its main ones (HD-11).
 *
 *  The Gradle plugin deliberately exempts test configurations — "integration tests legitimately wire
 *  sibling modules" — but the exemption is blanket, and every inverted edge this repo actually has lives
 *  inside it. :features-turns tests reaching a DIALECT is legitimate and stays legal here, while a provider
 *  reaching back into :features-turns is an inversion whether the wire is in main or in test.
 *
 *  Only the additions stand here: a main dependency is on the test compile classpath by construction, so
 *  [testPlane] takes that part from the build's own table and the two cannot disagree. [lawDriftViolations]
 *  refuses an addition for a module the table does not name, and one the table already allows.
 *
 *  Edges come from the build files, not konsist's package model: these are GRADLE-module edges, and
 *  a module can depend on another before any file imports it. */
private val TEST_ADDITIONS: Map<String, Set<String>> = mapOf(
    ":integrations-topology" to setOf(":integrations-observability"),
    // its tests build against the Codex provider's quirk profile, which consumes this bridge.
    ":integrations-codemode-bridge" to setOf(":integrations-providers-codex"),
    ":integrations-providers-openai" to setOf(":integrations-dialects-openai-chat"),
    // the transport serves any dialect; it must not know a CONCRETE provider (that is :app's job).
    ":features-turns" to DIALECTS + setOf(":integrations-observability", ":integrations-codemode-bridge"),
    // its tests stand on a dialect's own head, and on the Chat provider that is the one dialect no fixture of the
    // turn serves.
    ":features-harness" to DIALECTS + setOf(":integrations-claude-code", ":integrations-providers-openai"),
    // Tests exercise the provider-owned credential shapes StoredCredential loads through ServiceLoader.
    ":features-onboarding" to setOf(
        ":integrations-providers-codex",
        ":integrations-providers-grok",
        ":integrations-providers-kimi",
        ":integrations-providers-muse",
    ),
    // Tests exercise the real chat readiness probe and shared-head relay.
    ":features-server" to setOf(":integrations-dialects-openai-chat", ":features-share", ":features-launch"),
    // Tests sign a provider in with its own shapes and list the modes a build carries.
    ":features-setup" to setOf(
        ":modes-ccdsession",
        ":modes-tableapp",
        ":modes-visual",
        ":integrations-providers-codex",
    ),
)

/** What each module's test configurations may depend on: what [mainLaw] allows it, and its [additions]. */
private fun testPlane(
    mainLaw: Map<String, Set<String>>,
    additions: Map<String, Set<String>>,
    unrestricted: Set<String>,
): Map<String, Set<String>> =
    (mainLaw - unrestricted).mapValues { (module, allowed) -> allowed + additions[module].orEmpty() }

/** The key of [law] that governs [module]: its own, else the first pattern (`:modes-*`) it matches. */
private fun governing(law: Map<String, Set<String>>, module: String): String? =
    if (module in law) module else law.keys.firstOrNull { matches(it, module) }

/** What [module] may depend on under [law]. */
private fun lawFor(law: Map<String, Set<String>>, module: String): Set<String>? =
    governing(law, module)?.let { law[it] }

/** Whether the pattern entry [key] (`:modes-*`) governs [module]. */
private fun matches(key: String, module: String): Boolean = key.endsWith("*") && module.startsWith(key.dropLast(1))

/** [law] with each pattern entry replaced by an entry for every one of [modules] it governs. */
private fun expandedLaw(law: Map<String, Set<String>>, modules: Set<String>): Map<String, Set<String>> =
    law.filterKeys { !it.endsWith("*") } + modules.mapNotNull { module -> lawFor(law, module)?.let { module to it } }

/** Exempt from the direction law: :app is the composition root and may wire anything, and the rest are
 *  harnesses rather than product layers — the same set splice.module-law.gradle.kts calls `nonLibrary`. */
private val UNRESTRICTED_MODULES =
    setOf(":app", ":integrations-codemode-probes", ":quality-architecture", ":quality-compiler-plugin")

/** V4-91 (audit A rows 3, 10, 11): the two OS escapes :core may not reach for — SPAWNING A
 *  PROCESS and OPENING A NETWORK CONNECTION.
 *
 *  `core stays framework-free` above bans `io.ktor`, which is the FRAMEWORK half. This is the
 *  OPERATING-SYSTEM half: the domain describes what a turn is, and a domain that forks a child or
 *  dials a socket has stopped being a domain — the same reason the module law lets :core depend on
 *  nothing internal and on nothing outside kotlin/kotlinx.
 *
 *  NARROWED 2026-09-17 (review REDO). The first revision banned the java.net and java.nio.channels
 *  PACKAGES wholesale, which is a different and wrong law. What it actually named:
 *   · `java.net.URI` (core/topology/LocalProviderRule.kt) — a VALUE type. Parsing a base URL to ask
 *     whether it is loopback performs no I/O at all; banning it says nothing about the OS.
 *   · `java.nio.channels.FileChannel` / `FileLock` / `OverlappingFileLockException`
 *     (core/config/KeyStore.kt, core/util/JsonlSink.kt) — FILE I/O, which :core already owns openly
 *     through `java.nio.file` in sixty-odd files. A law that allows `Files.write` and forbids the
 *     file LOCK that makes it safe is not protecting a boundary, it is moving one arbitrarily.
 *   · `java.net.SocketException` / `UnknownHostException` (core/util/SafeFailureText.kt, as FQNs in
 *     a `when`) — EXCEPTION types. Classifying a failure someone else's socket produced is the
 *     domain's job; it opens nothing.
 *  All four are ALLOWED, deliberately and with this paragraph as the reason. The law is the
 *  audit's: no child processes, no network.
 *
 *  THREE MATCHERS, because the escapes are spelled three ways, and the spread is the whole reason
 *  an import denylist alone would have passed:
 *   · PREFIXES — `java.net.http.*` is the JDK HTTP client; every member of it is network I/O, so
 *     the package goes wholesale.
 *   · EXACT IMPORTS — the java.net types that actually open or resolve something. Named one by one
 *     rather than by package, because that is the only way `URI` and the exception types stay
 *     legal. A java.net type not on this list is allowed; adding one is a dated edit here.
 *   · REFERENCES — matched against the SOURCE, because `java.lang` is imported IMPLICITLY in every
 *     Kotlin file. `ProcessBuilder(...)` and `Runtime.getRuntime()` NEVER appear in an import list,
 *     so a law that only read imports could never see one.
 *
 *  A forbidden type is also caught when it is written FULLY QUALIFIED with no import
 *  (`java.net.Socket(...)` inline), which is why [coreEscapeViolations] makes a second pass over
 *  the non-import lines. Comments are blanked before any of the three: prose that names a type is no
 *  escape. The remedy for every finding is the same: declare a port in :core and implement it in :app (mirror FileIoTask / DirectoryProbe). */
private val CORE_FORBIDDEN_IMPORT_PREFIXES = listOf("java.net.http.")

/** The java.net types the review's narrowing (2026-09-17) keeps banned, named one by one rather
 *  than by package because that is the only way `java.net.URI` (a value type), `java.net.SocketException`
 *  / `java.net.UnknownHostException` (exception types the domain classifies, not opens) and the
 *  datagram, name-resolution and proxy-selection types stay legal. A java.net type not on this list
 *  is allowed; adding one is a dated edit here. */
private val CORE_FORBIDDEN_IMPORTS = setOf(
    "java.net.Socket",
    "java.net.ServerSocket",
    "java.net.URL",
    "java.net.HttpURLConnection",
)

/** Bare calls banned in :core main — see CORE_FORBIDDEN_IMPORT_PREFIXES. `Runtime.exec` is an instance
 *  method reachable only through the `Runtime.getRuntime()` factory, so the matcher spells the factory;
 *  the two are the one child-process escape. */
private val CORE_FORBIDDEN_REFERENCES = mapOf(
    "ProcessBuilder" to Regex("""ProcessBuilder\s*\("""),
    "Runtime.getRuntime" to Regex("""Runtime\s*\.\s*getRuntime\s*\("""),
)

/** The fully-qualified form of each banned type, as a BOUNDED matcher, longest name first.
 *
 *  THE BOUNDARY IS THE POINT, and it was measured rather than reasoned: `java.net.SocketException`
 *  CONTAINS `java.net.Socket`, so a plain `contains` reported
 *  core/src/main/kotlin/splice/core/util/SafeFailureText.kt:18 — a `when` branch classifying an
 *  exception someone else's socket threw — as :core dialling out. The negative lookahead is what
 *  keeps an exception type, and any future `java.net.URLStreamHandlerFactory`-shaped name, out.
 *  Longest first for the same family of reasons: `java.net.URLConnection` contains `java.net.URL`,
 *  and a set has no iteration order, so an unsorted scan names a nondeterministic type for one
 *  violation — which is how a message assertion becomes flaky and then gets deleted. */
private val CORE_FORBIDDEN_FQN_USES: List<Pair<String, Regex>> =
    CORE_FORBIDDEN_IMPORTS.sortedByDescending { it.length }
        .map { it to Regex(Regex.escape(it) + "(?![A-Za-z0-9_])") }

/** An import line and the name it imports, without its alias. */
private val IMPORT_LINE = Regex("""^\s*import\s+([\w.]+)""")

/** V4-91: one file's :core escapes, as violation lines. PURE so it can be proven against synthetic
 *  input — the live tree can red it today, but the day the fix row lands, a silently-deleted
 *  matcher would look exactly like a clean tree. Same discipline as the DR-165 guards above. */
private fun coreEscapeViolations(path: String, text: String): List<String> {
    val code = KotlinText.blankComments(text)
    return bannedImportViolations(path, code) +
        fullyQualifiedEscapeViolations(path, code) +
        forbiddenReferenceViolations(path, code)
}

/** First of the three escape matchers: a banned import, named or by java.net.http prefix. */
private fun bannedImportViolations(path: String, code: String): List<String> {
    val violations = mutableListOf<String>()
    val remedy = "declare a port in :core and implement it in :app (mirror FileIoTask/DirectoryProbe)."
    code.lineSequence().forEachIndexed { index, line ->
        val imported = IMPORT_LINE.find(line)?.groupValues?.get(1) ?: return@forEachIndexed
        val banned = CORE_FORBIDDEN_IMPORTS.contains(imported) ||
            CORE_FORBIDDEN_IMPORT_PREFIXES.any { imported.startsWith(it) }
        if (banned) {
            violations += "$path:${index + 1} imports $imported — :core opens no network; $remedy"
        }
    }
    return violations
}

/** Second of the three: the same types written fully qualified with no import. */
private fun fullyQualifiedEscapeViolations(path: String, code: String): List<String> {
    val violations = mutableListOf<String>()
    val remedy = "declare a port in :core and implement it in :app (mirror FileIoTask/DirectoryProbe)."
    code.lineSequence().forEachIndexed { index, line ->
        if (IMPORT_LINE.containsMatchIn(line)) return@forEachIndexed
        val hit = CORE_FORBIDDEN_FQN_USES.firstOrNull { it.second.containsMatchIn(line) }?.first
            ?: CORE_FORBIDDEN_IMPORT_PREFIXES.firstOrNull { line.contains(it) }
        if (hit != null) {
            violations += "$path:${index + 1} names $hit fully qualified — :core opens no network, " +
                "and skipping the import does not skip the law; $remedy"
        }
    }
    return violations
}

/** Third of the three: a banned call, in code and however it is spaced. */
private fun forbiddenReferenceViolations(path: String, code: String): List<String> =
    CORE_FORBIDDEN_REFERENCES.mapNotNull { (reference, call) ->
        call.find(code)?.let { match ->
            "$path:${KotlinText.lineOf(code, match.range.first)} uses $reference — :core spawns no process; " +
                "java.lang is imported implicitly, so no import denylist can see this. Declare a port " +
                "in :core and implement it in :app."
        }
    }

/** Synthetic fixture sources for `the core escape guard can actually fail` — the exact bytes the
 *  guard is proven against, hoisted out of the test method so the method stays under LongMethod. */

private const val CORE_ESCAPE_NARROWING_SOURCE = "package splice.core\n" +
    "import java.net.URI\n" +
    "import java.nio.channels.FileChannel\n" +
    "import java.nio.channels.FileLock\n" +
    "import java.nio.file.Path\n" +
    "/** A noexec mount surfaces here as ProcessBuilder's IOException. */\n" +
    "// ProcessBuilder(\"x\") and java.net.Socket(host, 1) belong to :app.\n" +
    "internal class Ok(val base: URI, val path: Path) {\n" +
    "    fun classify(e: Throwable) = when (e) {\n" +
    "        is java.net.SocketException, is java.net.UnknownHostException -> \"net\"\n" +
    "        else -> \"other\"\n" +
    "    }\n" +
    "}\n"

private const val CORE_ESCAPE_SOCKET_IMPORT_SOURCE = "package splice.core\nimport java.net.Socket\n"

private const val CORE_ESCAPE_ALIASED_IMPORT_SOURCE =
    "package splice.core\nimport java.net.Socket as S // the wire\nval s = S()\n"

private const val CORE_ESCAPE_HTTP_CLIENT_IMPORT_SOURCE = "package splice.core\nimport java.net.http.HttpClient\n"

private const val CORE_ESCAPE_FQN_URL_SOURCE = "package splice.core\nval u = java.net.URL(\"http://x\")\n"

private const val CORE_ESCAPE_PROCESS_BUILDER_SOURCE = "package splice.core\nval p = ProcessBuilder(\"x\").start()\n"

private const val CORE_ESCAPE_SPACED_CALL_SOURCE = "package splice.core\nval p = ProcessBuilder (\"x\").start()\n"

private const val CORE_ESCAPE_RUNTIME_EXEC_SOURCE = "package splice.core\nval r = Runtime.getRuntime().exec(\"x\")\n"

/** V4-91 (audit C row 4): the Gradle module law, PARSED — the one statement of what a module's
 *  MAIN configurations may depend on. It is what fails the build at configuration time, the main plane is
 *  graded against it here, and the test plane is it plus [TEST_ADDITIONS]. */
internal class ModuleLawFile(script: String, table: String) {
    private val stripped = withoutComments(script)

    /** project path -> allowed MAIN-configuration project dependencies, one `module -> deps` line each. */
    val mainLaw: Map<String, Set<String>> = table.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .associate { line ->
            val (module, deps) = line.split("->", limit = 2)
            module.trim() to MODULE_PATH_IN_SET.findAll(deps).map { it.value }.toSet()
        }

    /** The modules the build exempts from explicitApi and from the law — Konsist's own
     *  UNRESTRICTED_MODULES comment already claims this is the same set, so drift is a defect. */
    val nonLibrary: Set<String> = namedSet(stripped, "nonLibrary")

    /** The configurations the Gradle law actually checks. Parsed, not retyped, so "main plane"
     *  means here exactly what it means in the build. */
    val lawChecked: Set<String> = namedStrings(stripped, "lawChecked")

    companion object {
        /** Every `:module` path inside a `setOf(...)` body. */
        val MODULE_PATH_IN_SET = Regex(":[A-Za-z0-9._\\-]+")

        /** Every bare quoted token inside a `setOf(...)` body (configuration names). */
        val QUOTED_TOKEN = Regex("\"([A-Za-z0-9._\\-]+)\"")

        fun withoutComments(script: String): String = script
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//[^\n]*"), "")

        fun namedSet(text: String, name: String): Set<String> =
            MODULE_PATH_IN_SET.findAll(namedSetBody(text, name)).map { it.groupValues[0] }.toSet()

        fun namedStrings(text: String, name: String): Set<String> =
            QUOTED_TOKEN.findAll(namedSetBody(text, name)).map { it.groupValues[1] }.toSet()

        fun namedSetBody(text: String, name: String): String {
            val start = text.indexOf("val $name")
            require(start >= 0) { "splice.module-law.gradle.kts declares no `val $name`" }
            val open = text.indexOf('(', start)
            val close = text.indexOf(')', open)
            require(open in 0 until close) { "splice.module-law.gradle.kts: `val $name` is not a setOf(...)" }
            return text.substring(open + 1, close)
        }
    }
}

/** P3 (restructure §1.3): a module's Gradle id is its directory with `/` → `-`, stated once in
 *  settings.gradle.kts and read here from the build's own map — a module that moves keeps no old id.
 *  The pending set that let modules move one commit at a time left with the last move (PR 3). */
private fun idDerivationViolations(map: ProjectMap): List<String> {
    val violations = mutableListOf<String>()
    map.modules.sorted().forEach { module ->
        val directory = map.relativeDir(module)
        val derived = ":" + directory.replace('/', '-')
        if (derived != module) {
            violations += "$module lives at $directory but its id is not $derived — the id is derived " +
                "from the directory (`/` → `-`), stated once in settings.gradle.kts."
        }
    }
    return violations
}

/** V4-91: where this file and the build's module law stop describing one architecture, as violation lines. PURE.
 *
 *   · A MODULE THE BUILD GOVERNS — an addition for a module the Gradle law does not name governs nothing.
 *   · AN ADDITION — one the Gradle law already allows is a second copy of it, and hides the day the law drops it.
 *   · THE SAME HARNESS SET — Gradle's `nonLibrary` must equal UNRESTRICTED_MODULES, whose comment claims
 *     they are the same set. */
private fun lawDriftViolations(
    gradleMain: Map<String, Set<String>>,
    additions: Map<String, Set<String>>,
    gradleNonLibrary: Set<String>,
    unrestricted: Set<String>,
): List<String> {
    val violations = mutableListOf<String>()
    (additions.keys - gradleMain.keys).sorted().forEach { module ->
        violations += "TEST_ADDITIONS governs $module, which gradle/module-law.txt does not name — " +
            "fix the key or drop it; it currently governs nothing."
    }
    if (gradleNonLibrary != unrestricted) {
        violations += "the harness sets have drifted: splice.module-law.gradle.kts says nonLibrary=" +
            "${gradleNonLibrary.sorted()}, this file says UNRESTRICTED_MODULES=${unrestricted.sorted()}. " +
            "UNRESTRICTED_MODULES' own comment claims they are the same set."
    }
    additions.toSortedMap().forEach { (module, added) ->
        val repeated = added intersect gradleMain[module].orEmpty()
        if (repeated.isNotEmpty()) {
            violations += "$module: gradle/module-law.txt already allows ${repeated.sorted()} — drop it from " +
                "TEST_ADDITIONS, which holds only what the test plane adds."
        }
    }
    return violations
}

/** V4-91 (audit C row 4): a MAIN-plane allowance no build file declares, as violation lines. PURE.
 *
 *  Mirrors the stale-map arm the direction law already has for the law's keys ("names
 *  $module, which the project map does not include — it currently governs nothing"), one level
 *  down: an allowance nothing uses governs nothing either, and it reads as architecture that exists.
 *  The one live instance, `:providers-muse -> :dialects-anthropic` (:providers-muse's build
 *  file declares only :core/:upstream and MusePassthroughArm lives in :app — the allowance
 *  described a wire nobody ran), was dropped in V4-103: MusePassthroughArm stays in :app, so the
 *  provider module keeps only the :core/:upstream edges it actually declares. */
private fun staleAllowanceViolations(
    gradleMain: Map<String, Set<String>>,
    mainEdges: Set<Pair<String, String>>,
): List<String> = gradleMain.entries.sortedBy { it.key }.flatMap { (module, allowed) ->
    (allowed - mainEdges.filter { it.first == module }.map { it.second }.toSet()).sorted().map { dep ->
        "$module is allowed to depend on $dep and no build file declares that edge — drop the " +
            "allowance, or make the edge real. An allowance nothing uses governs nothing, and it " +
            "reads as architecture that exists."
    }
}

/** The pattern lines of [law] that govern none of [modules]: an exact line wins, so a module that has one is
 *  not theirs. */
private fun idlePatternViolations(law: Map<String, Set<String>>, modules: Set<String>): List<String> {
    val used = modules.mapNotNull { governing(law, it) }.toSet()
    return law.keys.filter { it.endsWith("*") && it !in used }
        .map { "$it governs no module in the project map — drop the pattern, or add the modules it is for." }
}

/** RATCHET ALLOWLIST — the inverted edges that already existed when this law landed, every one of them
 *  test-configuration only. Each line is DEBT, not permission: the law passes today, every NEW
 *  inversion fails immediately, and this map is the visible worklist. Delete a line when the edge goes
 *  — a listed edge that no longer exists FAILS the law, so the list cannot rot into blanket permission. */
private val DEPENDENCY_RATCHET: Map<Pair<String, String>, String> = mapOf(
    (":integrations-providers-grok" to ":features-turns") to
        "pre-existing, 2026-08-16, tracked for removal — grok's tests drive a real gateway server " +
        "(testImplementation + testFixtures); the harness belongs somewhere both can depend on.",
    (":integrations-providers-openai" to ":features-turns") to
        "pre-existing, 2026-08-16, tracked for removal — same shape and same fix as :providers-grok.",
    (":features-turns" to ":integrations-providers-codex") to
        "pre-existing, 2026-08-16, tracked for removal — two turn-serving tests still compile " +
        "against :providers-codex (AccountTurnSelectionTest ChatGPT-Account-ID, " +
        "CodexCodeModeReanchorTest CodexCodeModeBridge); other gateway tests now use " +
        "TestResponsesProvider.",
)

/** Synthetic drift-law inputs for `the drift guard can actually fail`, hoisted out of the test
 *  method for the same LongMethod reason as the core-escape fixtures above. Each returns the exact
 *  violation list the test asserts. */

private fun driftMatchingMaps(): List<String> = lawDriftViolations(
    gradleMain = mapOf(":core" to emptySet(), ":spi" to setOf(":core"), ":app" to emptySet()),
    additions = mapOf(":spi" to setOf(":fixtures")),
    gradleNonLibrary = setOf(":app"),
    unrestricted = setOf(":app"),
)

private fun driftGhostKey(): List<String> = lawDriftViolations(
    gradleMain = mapOf(":core" to emptySet()),
    additions = mapOf(":ghost" to emptySet()),
    gradleNonLibrary = emptySet(),
    unrestricted = emptySet(),
)

private fun driftHarnessSets(): List<String> = lawDriftViolations(
    gradleMain = mapOf(":core" to emptySet()),
    additions = emptyMap(),
    gradleNonLibrary = setOf(":app", ":spikes"),
    unrestricted = setOf(":app"),
)

private fun driftRepeatedAllowance(): List<String> = lawDriftViolations(
    gradleMain = mapOf(":spi" to setOf(":core")),
    additions = mapOf(":spi" to setOf(":core", ":fixtures")),
    gradleNonLibrary = emptySet(),
    unrestricted = emptySet(),
)

/** P0: the synthetic build files the nested-module proof grades. Small enough to read, and
 *  independent of the live build's map — a proof that borrowed the real law would move with it. */

private const val NESTED_MODULE_LAW_TABLE = ":provider-x -> :core"

private val NESTED_MODULE_LAW_SOURCE = """
    val nonLibrary = setOf(":app")
    val lawChecked = setOf("api", "implementation")
""".trimIndent()

private val NESTED_MODULE_BUILD_FILE = """
    dependencies {
        implementation(project(":daemon-head"))
    }
""".trimIndent()

class ModuleLawsTest {

    // P0: the module set and every module's directory come from the BUILD, through one channel
    // that fails by name when it is absent — see ProjectMap.kt. This replaces both the
    // settings.gradle.kts regex and the `root/<id>` path arithmetic below it.
    private val map = ProjectMap.fromSystemProperties()

    // V4-91 (audit A rows 3, 10, 11): the OS half of the same law — no child processes, no network.
    // See CORE_FORBIDDEN_IMPORT_PREFIXES for the three matchers, and for the dated reason
    // java.net.URI, the java.net exception types and java.nio.channels file locking are ALLOWED.
    @Test
    fun `core reaches no OS escape - no child processes and no network in core main`() {
        val dir = map.mainSources(":core")
        org.junit.jupiter.api.Assertions.assertTrue(dir.isDirectory) {
            "${map.relativeDir(":core")}/src/main/kotlin is missing — a law that cannot read the " +
                "module it governs must not pass; fix the project map (ProjectMap.kt) or the " +
                "module layout."
        }
        val files = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val violations = files.sortedBy { it.path }.flatMap { file ->
            coreEscapeViolations(file.relativeTo(map.root).path, file.readText())
        }
        org.junit.jupiter.api.Assertions.assertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "CORE OS-ESCAPE LAW (V4-91, audit A rows 3/10/11) violated:\n  - ",
            )
        }
    }

    // V4-91: the escape matcher proven against SYNTHETIC input. The live tree reds it at one locus
    // today, but the day V4-103 lands a deleted matcher would look exactly like a clean :core —
    // which is the unfalsifiable shape DR-165 removed from the slot-header law. The BORING cases
    // are the ones that get waved through, so every deliberately-allowed spelling is pinned here
    // too: without them the narrowing is a claim in a comment rather than a checked property.
    @Test
    fun `the core escape guard can actually fail - V4-91`() {
        assertEquals(
            emptyList<String>(),
            coreEscapeViolations("core/src/main/kotlin/splice/core/Ok.kt", CORE_ESCAPE_NARROWING_SOURCE),
            "java.net.URI, java.nio.channels and prose naming ProcessBuilder are allowed",
        )
        // Each spelling of an escape must fail BY NAME with its line; the `when` branch above is the
        // regression test for the substring hazard (java.net.SocketException CONTAINS java.net.Socket).
        mapOf(
            "core/X.kt" to (CORE_ESCAPE_SOCKET_IMPORT_SOURCE to "java.net.Socket"),
            "core/A.kt" to (CORE_ESCAPE_ALIASED_IMPORT_SOURCE to "java.net.Socket"),
            "core/H.kt" to (CORE_ESCAPE_HTTP_CLIENT_IMPORT_SOURCE to "java.net.http.HttpClient"),
            "core/F.kt" to (CORE_ESCAPE_FQN_URL_SOURCE to "java.net.URL"),
            "core/Z.kt" to (CORE_ESCAPE_PROCESS_BUILDER_SOURCE to "ProcessBuilder"),
            "core/S.kt" to (CORE_ESCAPE_SPACED_CALL_SOURCE to "ProcessBuilder"),
            "core/W.kt" to (CORE_ESCAPE_RUNTIME_EXEC_SOURCE to "Runtime.getRuntime"),
        ).forEach { (path, fixture) ->
            assertHit(coreEscapeViolations(path, fixture.first), "$path:2", fixture.second) {
                "$path must fail BY NAME with its line"
            }
        }
    }

    // HD-11: the dormant-rule repair, module-graph half. A rule set that nothing routes reports zero
    // findings forever (.rules/kotlin did, for a month) — and so does an architecture diagram that
    // lives only in a doc. This makes the direction executable, and its exceptions countable.
    //
    // V4-91: the MAIN plane is graded against the BUILD's own map, gradle/module-law.txt (the file
    // splice.module-law.gradle.kts enforces). The configurations that count as "main" are read from that
    // script (`lawChecked`), so the split this test draws is the split the build enforces, and
    // TEST_ADDITIONS says what the rest, the test plane, may reach beyond it.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `module dependency direction - main plane from the build, test plane from this file`() {
        val law = moduleLaw()
        val violations = moduleDirectionViolations(
            map = map,
            law = law,
            additions = TEST_ADDITIONS,
            unrestricted = UNRESTRICTED_MODULES,
            ratchet = DEPENDENCY_RATCHET.keys,
        )
        org.junit.jupiter.api.Assertions.assertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "MODULE DEPENDENCY DIRECTION (HD-11, V4-91) violated:\n  - ",
            )
        }
    }

    // P0 (restructure §6.1) — THE RED PROOF for the project map, on the law that matters most: the
    // forbidden edge lives in a module whose directory is NESTED (providers/x), the case both old
    // readings lost. ArchitectureLawsTest.kt:35-43 listed only the root's immediate children, and
    // this file's resolver composed root/provider-x/build.gradle.kts and `return emptySet()` on
    // the miss — so against the OLD logic this fixture yields NO edges and reports compliance.
    @Test
    fun `a NESTED module's forbidden edge is graded and named - P0`(@TempDir temp: File) {
        val buildFile = File(temp, "providers/x/build.gradle.kts")
        check(buildFile.parentFile.mkdirs()) { "the fixture module directory was not created" }
        buildFile.writeText(NESTED_MODULE_BUILD_FILE)
        val violations = moduleDirectionViolations(
            map = ProjectMap.parse(temp, ":provider-x=providers/x", fixtureNotSwept),
            law = ModuleLawFile(NESTED_MODULE_LAW_SOURCE, NESTED_MODULE_LAW_TABLE),
            additions = emptyMap(),
            unrestricted = emptySet(),
            ratchet = emptySet(),
        )
        assertHit(violations, ":provider-x", ":daemon-head") {
            "a module under providers/ must be graded exactly like a flat one"
        }
    }

    // V4-91 (audit C row 4): the build's law and this file must keep describing ONE architecture. See
    // lawDriftViolations for the ways they could drift apart.
    @Test
    fun `the module law maps do not drift - V4-91`() {
        val law = moduleLaw()
        val violations = lawDriftViolations(
            gradleMain = law.mainLaw,
            additions = TEST_ADDITIONS,
            gradleNonLibrary = law.nonLibrary,
            unrestricted = UNRESTRICTED_MODULES,
        )
        org.junit.jupiter.api.Assertions.assertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "MODULE LAW DRIFT (V4-91) — the build's map and this file disagree:\n  - ",
            )
        }
    }

    // V4-91: the drift guard proven against SYNTHETIC input. The live maps line up today, so with
    // the check deleted this suite would still pass — the unfalsifiable shape DR-165 exists to
    // remove. The boring cases are the ones that get waved through, so all four are here.
    @Test
    fun `the drift guard can actually fail - V4-91`() {
        assertEquals(
            emptyList<String>(),
            driftMatchingMaps(),
            "a harness set that agrees, and an addition the build's law does not already allow",
        )
        assertHit(driftGhostKey(), ":ghost") { "a key only this file has governs nothing" }
        assertHit(driftHarnessSets(), "nonLibrary=[:app, :spikes]") { "the two harness sets must be one set" }
        assertHit(driftRepeatedAllowance(), ":spi", "[:core]") { "a copy of a main allowance is no addition" }

        // The test plane is the main law plus the additions, and a module neither names fails BY NAME.
        val main = mapOf(":core" to emptySet<String>(), ":spi" to setOf(":core"), ":app" to emptySet())
        val plane = testPlane(main, mapOf(":spi" to setOf(":fixtures")), setOf(":app"))
        assertEquals(mapOf(":core" to emptySet<String>(), ":spi" to setOf(":core", ":fixtures")), plane)
        assertHit(
            unaccountedModuleViolations(setOf(":core", ":spi", ":app", ":new"), plane, setOf(":app")),
            ":new",
            "UNRESTRICTED_MODULES",
        ) { "a forgotten module must fail BY NAME" }
    }

    // V4-91 (audit C row 4): a main-plane allowance no build file declares. RED on this tree today
    // by design — `:providers-muse -> :dialects-anthropic` is the row's own example, and
    // the fix row either drops the allowance or makes the edge real. The wall's job is to name it.
    // P3 (restructure §1.3): id ↔ directory, from the build's map (see idDerivationViolations).
    @Test
    fun `every module id derives from its directory - P3`() {
        assertEquals(emptyList<String>(), idDerivationViolations(map), "a moved module keeps no old id")
        assertHit(
            idDerivationViolations(ProjectMap.parse(File("."), ":gateway=daemon/head", fixtureNotSwept)),
            ":gateway",
            ":daemon-head",
        ) { "a moved module whose id was left behind must fail BY NAME" }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `no main-plane allowance is stale - V4-91`() {
        val law = moduleLaw()
        val mainEdges = map.modules.flatMap { module ->
            configuredEdges(map, module)
                .filter { it.first in law.lawChecked }
                .map { module to it.second }
        }.toSet()
        // A pattern line (`:modes-*`) is a rule for every module it matches, today's and the next one's, and the edge each
        // mode has is laid by its convention plugin (splice.mode), never by its one-line build file. So a pattern is stale
        // when it governs no module at all, and its allowances are not read edge by edge.
        val violations = staleAllowanceViolations(law.mainLaw.filterKeys { !it.endsWith("*") }, mainEdges) +
            idlePatternViolations(law.mainLaw, map.modules)
        org.junit.jupiter.api.Assertions.assertTrue(violations.isEmpty()) {
            violations.joinToString(
                separator = "\n  - ",
                prefix = "STALE MODULE-LAW ALLOWANCE (V4-91, audit C row 4):\n  - ",
            )
        }
    }

    // V4-91: the stale-allowance guard proven against SYNTHETIC input, so it keeps meaning something
    // after the fix row makes the live tree green. Mirrors the :324-style stale-map arm the direction
    // law already has for the law's keys, one level down.
    @Test
    fun `the stale-allowance guard can actually fail - V4-91`() {
        assertEquals(
            emptyList<String>(),
            staleAllowanceViolations(
                mapOf(":spi" to setOf(":core"), ":core" to emptySet()),
                setOf(":spi" to ":core"),
            ),
            "an allowance whose edge is declared is not stale, and an empty allowance cannot be",
        )
        assertHit(
            staleAllowanceViolations(mapOf(":spi" to setOf(":core", ":ghost")), setOf(":spi" to ":core")),
            ":spi",
            ":ghost",
        ) { "an allowance nothing declares must fail BY NAME" }
        assertHit(
            staleAllowanceViolations(mapOf(":spi" to setOf(":core")), setOf(":other" to ":core")),
            ":spi",
            ":core",
        ) { "another module's edge to the same dep does not justify this module's allowance being kept" }

        val patterned = mapOf(":modes-api" to setOf(":core"), ":modes-*" to setOf(":core", ":modes-api"))
        assertEquals(emptyList<String>(), idlePatternViolations(patterned, setOf(":modes-api", ":modes-echo")))
        assertHit(idlePatternViolations(patterned, setOf(":modes-api")), ":modes-*") {
            "a pattern whose only match has an exact line governs nothing"
        }
    }

    // V4-91: the configuration-aware edge matcher, pinned by fixture for the same reason DR-112
    // pinned the path-only one — the plane an edge lands on is now decided by its CONFIGURATION, so
    // an edge whose configuration the matcher misreads is graded by the wrong map entirely.
    @Test
    fun `every gradle spelling of a CONFIGURED project edge is seen - V4-91`() {
        val script = """
            dependencies {
                implementation(project(":core"))
                api(project(path = ":spi"))
                testImplementation(project( ":daemon-head" ))
                testImplementation(testFixtures(project(":features-turns")))
                testFixturesImplementation(project(":core"))
                implementation(project(":app", configuration = "shadow"))
                implementation(project(  path  =  ":daemon-control"  ))
                // implementation(project(":commented-out"))
            }
        """.trimIndent()
        assertEquals(
            setOf(
                "implementation" to ":core",
                "api" to ":spi",
                "testImplementation" to ":daemon-head",
                "testImplementation" to ":features-turns",
                "testFixturesImplementation" to ":core",
                "implementation" to ":app",
                "implementation" to ":daemon-control",
            ),
            configuredEdgesIn(script),
            "every Gradle spelling must be seen WITH the configuration that decides its plane",
        )
    }

    /** V4-91: the BUILD's module law, parsed. Read per call rather than cached in a field: these
     *  tests are cheap, and a lazily-cached parse is a parse whose failure surfaces in whichever
     *  test happened to run first. build-logic is an included BUILD, not a subproject, so it is
     *  the one path here the project map does not carry. */
    private fun moduleLaw(): ModuleLawFile = ModuleLawFile(
        script = File(map.root, "build-logic/src/main/kotlin/splice.module-law.gradle.kts").readText(),
        table = File(map.root, "gradle/module-law.txt").readText(),
    )

    /** V4-91: (configuration, project path) for every edge a module's build file declares. The
     *  configuration is what decides which PLANE the edge is graded on, so it travels with it.
     *
     *  P0: the build file is resolved THROUGH THE PROJECT MAP and a missing one is a hard failure
     *  ([ProjectMap.buildFile]). This resolver used to compose `root/<id>/build.gradle.kts` and
     *  `return emptySet()` when that file did not exist — so a module in a subdirectory, or one
     *  whose build file was deleted, kept every law green while being graded on no edges at all. */
    private fun configuredEdges(map: ProjectMap, module: String): Set<Pair<String, String>> =
        configuredEdgesIn(map.buildFile(module).readText()).filterNot { it.second == module }.toSet()

    /** The pure half of [configuredEdges], pinned by a fixture for the DR-112 reason: an edge whose
     *  configuration the matcher misreads is graded against the wrong map, silently. */
    private fun configuredEdgesIn(script: String): Set<Pair<String, String>> =
        CONFIGURED_DEPENDENCY.findAll(stripComments(script))
            .map { it.groupValues[1] to it.groupValues[2] }
            .toSet()

    /** Block and line comments out: a commented-out dependency is not an edge. */
    private fun stripComments(text: String): String =
        text.replace(BLOCK_COMMENT, "").replace(LINE_COMMENT, "")

    /** V4-91: every module-direction violation, in the order the original test accumulated them —
     *  unaccounted modules and stale law keys first, then main-plane, test-plane and ratchet edges.
     *
     *  P0: the modules and their build files come from [map], and the additions and exemptions are
     *  PARAMETERS rather than reads of this file's constants, so the whole law can be run against a
     *  synthetic tree — which is what proves a NESTED module is graded at all. */
    private fun moduleDirectionViolations(
        map: ProjectMap,
        law: ModuleLawFile,
        additions: Map<String, Set<String>>,
        unrestricted: Set<String>,
        ratchet: Set<Pair<String, String>>,
    ): List<String> {
        val plane = expandedLaw(testPlane(law.mainLaw, additions, unrestricted), map.modules)
        val violations = unaccountedModuleViolations(map.modules, plane, unrestricted)
        val edges = map.modules.flatMap { module ->
            configuredEdges(map, module).map { (configuration, dep) -> Triple(module, configuration, dep) }
        }
        val mainEdges = edges.filter { it.second in law.lawChecked }.map { it.first to it.third }.toSet()
        val testEdges = edges.filterNot { it.second in law.lawChecked }.map { it.first to it.third }.toSet()
        return violations +
            mainPlaneEdgeViolations(law, mainEdges) +
            testPlaneEdgeViolations(testEdges, plane, ratchet) +
            staleRatchetViolations(mainEdges, testEdges, ratchet)
    }

    private fun unaccountedModuleViolations(
        modules: Set<String>,
        testPlane: Map<String, Set<String>>,
        unrestricted: Set<String>,
    ): List<String> {
        val violations = mutableListOf<String>()
        (modules - testPlane.keys - unrestricted).forEach { module ->
            violations += "$module is in the project map but in neither gradle/module-law.txt " +
                "nor UNRESTRICTED_MODULES — add it to the law (preferred) or justify it as a harness."
        }
        (testPlane.keys - modules).forEach { module ->
            violations += "gradle/module-law.txt names $module, which the project map does not " +
                "include — fix the key or drop it; it currently governs nothing."
        }
        return violations
    }

    private fun mainPlaneEdgeViolations(
        law: ModuleLawFile,
        mainEdges: Set<Pair<String, String>>,
    ): List<String> = mainEdges.sortedBy { it.first + it.second }.mapNotNull { (module, dep) ->
        val allowed = lawFor(law.mainLaw, module) ?: return@mapNotNull null
        if (dep in allowed) return@mapNotNull null
        "$module may not depend on $dep in a MAIN configuration (the build's map " +
            "allows ${allowed.sorted()}). This is also a configuration-time build error; the " +
            "law repeats it so the failure names the edge. Change the map in " +
            "gradle/module-law.txt if the architecture moved."
    }

    private fun testPlaneEdgeViolations(
        testEdges: Set<Pair<String, String>>,
        testPlane: Map<String, Set<String>>,
        ratchet: Set<Pair<String, String>>,
    ): List<String> =
        testEdges.sortedBy { it.first + it.second }.mapNotNull { (module, dep) ->
            val allowed = testPlane[module] ?: return@mapNotNull null
            if (dep in allowed) return@mapNotNull null
            if ((module to dep) in ratchet) return@mapNotNull null
            "$module may not depend on $dep in a TEST configuration (allowed: " +
                "${allowed.sorted()}). The direction is the architecture. If the edge is deliberate " +
                "and temporary, add '\"$module\" to \"$dep\"' to DEPENDENCY_RATCHET in this file with " +
                "a dated reason; otherwise invert it (depend on the port, not the layer above)."
        }

    private fun staleRatchetViolations(
        mainEdges: Set<Pair<String, String>>,
        testEdges: Set<Pair<String, String>>,
        ratchet: Set<Pair<String, String>>,
    ): List<String> =
        ratchet.filterNot { it in mainEdges || it in testEdges }.map { edge ->
            "DEPENDENCY_RATCHET still lists ${edge.first} -> ${edge.second}, which no longer exists — " +
                "delete the entry so the list keeps meaning 'known debt'."
        }

    private companion object {
        // DR-112/V4-91: every Gradle spelling of a project edge, plus the CONFIGURATION that decides its
        // plane, plus the
        // `testFixtures(project(...))` wrapper the path-only matcher swallowed without noticing.
        val CONFIGURED_DEPENDENCY = Regex(
            """([A-Za-z][A-Za-z0-9]*)\s*\(\s*(?:testFixtures\s*\(\s*)?project\(\s*(?:path\s*=\s*)?""" +
                """"(:[A-Za-z0-9._-]+)"""",
        )
        val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        val LINE_COMMENT = Regex("//[^\n]*")
    }
}
