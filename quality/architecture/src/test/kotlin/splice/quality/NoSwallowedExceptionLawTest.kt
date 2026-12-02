// Architecture law: zero swallowed exceptions, zero disguised no-op catches, and zero
// Cancellables.discard calls across the entire Kotlin repository (Phase 1B).
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

internal class NoSwallowedExceptionLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `detekt config enforces zero swallowed exceptions and forbids suppressing them`() {
        val configFile = File(map.root, NoSwallowedExceptions.DETEKT_CONFIG_PATH)
        assertTrue(configFile.isFile, "${NoSwallowedExceptions.DETEKT_CONFIG_PATH} is missing")
        val problems = DetektExceptionPosture.check(configFile.readText())
        assertTrue(problems.isEmpty()) {
            "detekt exception posture weakened:\n" + problems.joinToString("\n")
        }
    }

    @Test
    fun `quality modules have zero swallowed exceptions or Cancellables discard calls`() {
        val qualityFiles = listOf(":quality-architecture", ":quality-compiler-plugin")
            .filter { it in map.modules }
            .flatMap { module ->
                listOf("src/main", "src/test").flatMap { set ->
                    val dir = File(map.dir(module), set)
                    if (dir.isDirectory) {
                        dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
                    } else {
                        emptyList()
                    }
                }
            }
            .sortedBy { it.path }
        assertTrue(qualityFiles.isNotEmpty(), "quality modules census is empty")
        val violations = qualityFiles.flatMap { file ->
            NoSwallowedExceptions.scanSource(KotlinText.rel(map, file), file.readText())
        }
        assertTrue(violations.isEmpty()) {
            "${violations.size} swallowed exception(s) in quality modules:\n" + violations.joinToString("\n")
        }
    }

    @Test
    fun `no Kotlin file in the repository swallows an exception or calls Cancellables discard`() {
        val files = NoSwallowedExceptions.allKotlinFiles(map)
        assertTrue(files.size > 100, "whole-repo Kotlin census is incomplete (${files.size} files)")
        val violations = files.flatMap { file ->
            NoSwallowedExceptions.scanSource(KotlinText.rel(map, file), file.readText())
        }
        assertTrue(violations.isEmpty()) {
            "${violations.size} swallowed exception / discard violation(s):\n" +
                violations.take(100).joinToString("\n") +
                if (violations.size > 100) "\n... and ${violations.size - 100} more" else ""
        }
    }

    @Test
    fun `INVALID - swallowed catches and disguised no-ops are refused`() {
        val mutants = mapOf(
            "underscore param" to "fun f() { try { a() } catch (_: IOException) { fallback() } }",
            "ignored param" to "fun f() { try { a() } catch (ignored: IOException) { fallback() } }",
            "expected param" to "fun f() { try { a() } catch (expectedFailure: IOException) { fallback() } }",
            "empty catch" to "fun f() { try { a() } catch (e: IOException) { } }",
            "comment-only catch" to "fun f() { try { a() } catch (e: IOException) { /* ok */ } }",
            "unused named param" to "fun f() { try { a() } catch (e: IOException) { fallback() } }",
            "val _ = e" to "fun f() { try { a() } catch (e: IOException) { val _ = e; fallback() } }",
            "var _ = e" to "fun f() { try { a() } catch (e: IOException) { var _ = e; fallback() } }",
            "val _ = e.message" to "fun f() { try { a() } catch (e: IOException) { val _ = e.message; fallback() } }",
            "bare statement e" to "fun f() { try { a() } catch (e: IOException) { e; fallback() } }",
            "bare statement e.message" to "fun f() { try { a() } catch (e: IOException) { e.message; fallback() } }",
            "bare statement e.toString()" to
                "fun f() { try { a() } catch (e: IOException) { e.toString(); fallback() } }",
            "bare statement e.hashCode()" to
                "fun f() { try { a() } catch (e: IOException) { e.hashCode(); fallback() } }",
            "bare statement e.javaClass" to
                "fun f() { try { a() } catch (e: IOException) { e.javaClass; fallback() } }",
            "tail discarded e in Unit fn" to "fun f() { try { a() } catch (e: IOException) { e } }",
            "e.let empty" to "fun f() { try { a() } catch (e: IOException) { e.let {} } }",
            "e.also empty" to "fun f() { try { a() } catch (e: IOException) { e.also { /* noop */ } } }",
            "Unit.also { e }" to "fun f() { try { a() } catch (e: IOException) { Unit.also { e } } }",
            "run { e }" to "fun f() { try { a() } catch (e: IOException) { run { e } } }",
            "unused local copy val x = e" to
                "fun f() { try { a() } catch (e: IOException) { val x = e; fallback() } }",
            "shadowed param in nested lambda" to
                "fun f(xs: List<Int>) { try { a() } catch (e: IOException) { xs.forEach { e -> log(e) } } }",
        )
        for ((label, code) in mutants) {
            val hits = NoSwallowedExceptions.scanSource("Mutant.kt", code)
            assertTrue(hits.isNotEmpty(), "mutant '$label' MUST fail, but passed")
        }
    }

    @Test
    fun `INVALID - Cancellables discard calls are refused while domain discard methods pass`() {
        val bad = listOf(
            "fun f() { Cancellables.discard(result, \"reason\") }",
            "fun f() { splice.core.util.Cancellables.discard(result, \"reason\") }",
            "fun f() { runCatching { close() }.discard(\"closing\") }",
        )
        for (code in bad) {
            assertTrue(NoSwallowedExceptions.scanSource("Bad.kt", code).isNotEmpty(), "must refuse: $code")
        }
        val good = listOf(
            "fun f() { folders.discard(pending.directory) }",
            "fun f() { files.discard(id) }",
            "fun f() { routes.discard(call) }",
        )
        for (code in good) {
            assertEquals(emptyList<String>(), NoSwallowedExceptions.scanSource("Good.kt", code), "must allow: $code")
        }
    }

    @Test
    fun `INVALID - weakened detekt exception config is refused`() {
        val real = File(map.root, NoSwallowedExceptions.DETEKT_CONFIG_PATH).readText()
        assertEquals(emptyList<String>(), DetektExceptionPosture.check(real))
        assertHit(
            DetektExceptionPosture.check(
                real.replace("ignoredExceptionTypes: []", "ignoredExceptionTypes:\n      - 'NumberFormatException'"),
            ),
            "ignoredExceptionTypes",
        ) { "adding an ignored exception type must fail" }
        assertHit(
            DetektExceptionPosture.check(
                real.replaceFirst("allowedExceptionNameRegex: '^$'", "allowedExceptionNameRegex: '_|ignore.*'"),
            ),
            "SwallowedException.allowedExceptionNameRegex",
        ) { "widening SwallowedException allowedExceptionNameRegex must fail" }
        assertHit(
            DetektExceptionPosture.check(
                real.replace(
                    "EmptyCatchBlock:\n    active: true\n    allowedExceptionNameRegex: '^$'",
                    "EmptyCatchBlock:\n    active: true",
                ),
            ),
            "EmptyCatchBlock.allowedExceptionNameRegex",
        ) { "dropping EmptyCatchBlock allowedExceptionNameRegex must fail" }
        assertHit(
            DetektExceptionPosture.check(real.replace("      - 'EmptyCatchBlock'\n", "")),
            "EmptyCatchBlock",
        ) { "dropping EmptyCatchBlock from ForbiddenSuppress must fail" }
    }

    @Test
    fun `VALID - genuine exception handling patterns pass`() {
        val validCases = mapOf(
            "rethrow" to "fun f() { try { a() } catch (e: IOException) { throw e } }",
            "wrap with cause" to
                "fun f() { try { a() } catch (e: IOException) { throw IllegalStateException(\"x\", e) } }",
            "HandledFailures.record" to
                "fun f() { try { a() } catch (e: IOException) { HandledFailures.record(\"op\", e) } }",
            "SafeFailureText log" to
                "fun f() { try { a() } catch (e: IOException) { log(\"failed: \${SafeFailureText.render(e)}\") } }",
            "simple string template interpolation" to
                "fun f(): String = try { a(); \"\" } catch (e: IOException) { \"err: \$e\" }",
            "block string template interpolation" to
                "fun f(): String = try { a(); \"\" } catch (e: IOException) { \"err: \${e.message}\" }",
            "class literal in log" to
                "fun f() { try { a() } catch (e: IOException) { log(\"failed (\${e::class.simpleName})\") } }",
            "Result.failure" to
                "fun f(): Result<Int> = try { Result.success(a()) } catch (e: IOException) { Result.failure(e) }",
            "value-position try returning message" to
                "fun f(): String? = try { a(); null } catch (e: IOException) { e.message }",
            "assigned to field" to
                "class C { var err: Throwable? = null; fun f() { try { a() } catch (e: IOException) { err = e } } }",
            "when branch on exception" to
                "fun f(): Int = try { a() } catch (e: Exception) { " +
                "when (e) { is IOException -> -1; else -> throw e } }",
            "string fixture does not trigger" to
                "val s = \"\"\"fun fake() { try { a() } catch (_: Exception) {} }\"\"\"",
            "discarding non-exception Boolean alongside genuine handling" to
                "fun f() { try { a() } catch (e: IOException) { " +
                "HandledFailures.record(\"op\", e); val _ = Files.deleteIfExists(p) } }",
        )
        for ((label, code) in validCases) {
            val hits = NoSwallowedExceptions.scanSource("Valid.kt", code)
            assertEquals(emptyList<String>(), hits, "valid case '$label' must pass, got: $hits")
        }
    }
}
