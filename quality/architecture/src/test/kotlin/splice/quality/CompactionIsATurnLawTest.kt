// NEW: CX-02's structural half — a compaction is built EXACTLY like a turn, in every dialect that
// exists and every dialect that will (ported from the cx_02_compaction_is_a_turn wall, §2.7).
//
// THE LAW (operator, 2026-09-05): the compaction request has to use the same model, the same
// reasoning, the same tools, everything as the session. The backend's prompt cache is an
// exact-prefix match, so every compact-only reshaping a builder does — a directive appended to
// instructions, tools or tool_choice stripped, tool results folded, images dropped, an effort pin —
// moves the prefix from token zero, and the most expensive turn class there is reads the whole
// transcript cold. Measured 2026-09-05: compact cached_tokens=0 on every model, on every dialect.
//
// WHAT GRADES WHAT, and which one is the real guarantee. The BYTE-IDENTITY CANARY is the real one:
// each dialect's builder test builds one body as a turn and as a compaction and asserts the request
// bytes are equal. It is transitively complete — it catches a reshaping anywhere in the builder's
// call graph, including a helper file nobody thought to list. This law does NOT re-grade that; it
// makes the canary non-optional, which is the one thing the canary cannot do for itself: a dialect
// that ships a request builder with no canary test is invisible to a passing test suite.
//
// THE DENOMINATOR IS THE TREE. The wall this replaces carried two hand-written maps: five builder
// paths and three canary paths. A fourth dialect is green in both on the day it lands. Here, every
// *RequestBuilder.kt under integrations/dialects/ is found by sweeping, and each one's module must carry a test
// NAMED by the canary sentence that runs and asserts the two bodies equal. Add a dialect, and the law names it.
//
// THE TOKEN BAN IS SECONDARY AND SAYS SO. Naming a compact-shaping symbol in a builder is the early
// signal; the canary is the proof. The ban reads comment-stripped code, because all three builders
// carry long comments ABOUT compact shaping explaining why they no longer do it, and a scanner that
// could not tell prose from code would red the very files that document the law.
//
// SCOPED TO BUILDERS, NOT TO integrations/dialects/. Widening the ban to every dialect source was measured and
// rejected: seven reads of the compact flag live in the RESPONSE path and the cache policy —
// ResponsesTurnSeams.kt:57-77, ReasoningCachePolicy.kt:23, ResponsesOutcomePayload.kt:41 — where
// consulting it is correct. A law that reds correct code teaches readers to ignore it.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal object CompactionIsATurn {
    const val CANARY: String = "compaction is built byte-identical to a turn"

    private val BUILDER = Regex("^integrations/dialects/([^/]+)/src/main/.*/[A-Za-z]*RequestBuilder\\.kt$")
    private val TEST_OF_MODULE = Regex("^integrations/dialects/([^/]+)/src/test/.*\\.kt$")

    /** A compact-only reshaping of the request, by name. */
    private val FORBIDDEN = listOf(
        "withCompactDirective",
        "compactDirective",
        "CompactInstructions",
        "compactAwareInstructions",
        "compactAwareSystem",
        "compactEffortPin",
        "compactEffort",
        "COMPACT MODE",
    )

    /** Reading the flag at all. Allowed ONLY where it is handed to TurnMeta for the response side. */
    private val COMPACT_READ = Regex("\\b(?:opts|meta)\\.compact\\b|\\bcompact\\b\\s*\\)|!compact\\b|\\(compact\\)")
    private val COMPACT_HANDOFF = Regex("\\bcompact\\s*=\\s*(?:opts\\.)?compact(?=\\s*[,)])")

    private val ACTIVE_TEST = Regex("@Test\\b")
    private val SKIPPED_TEST = Regex("@(?:Disabled|Ignore)")
    private val ASSERT_EQUALS = Regex("\\bassertEquals\\s*\\(")

    /** One side of the canary's comparison: a whole request, or its text, never a field of it. */
    private val WHOLE_REQUEST = Regex("(\\w+)((?:\\.req)?(?:\\.toString\\(\\))?)")
    private const val COMPACT_ARGUMENT = "compact=true"
    private val COMPACT_DROPPED = Regex("$COMPACT_ARGUMENT,|,$COMPACT_ARGUMENT|$COMPACT_ARGUMENT")

    /** Pure: main sources and test sources, each repo-relative path -> text. */
    fun audit(main: Map<String, String>, tests: Map<String, String>): List<String> {
        val builders = main.keys.filter { BUILDER.matches(it) }.sorted()
        if (builders.isEmpty()) {
            return listOf(
                "no *RequestBuilder.kt under integrations/dialects/ was swept — this law's denominator is the tree, " +
                    "so an empty sweep means the extractor or the project map broke, not that every dialect complies",
            )
        }
        val problems = mutableListOf<String>()
        builders.forEach { rel ->
            problems += canaryProblems(rel, tests)
            problems += shapingProblems(rel, main.getValue(rel))
        }
        return problems
    }

    private fun canaryProblems(builderPath: String, tests: Map<String, String>): List<String> {
        val module = BUILDER.find(builderPath)!!.groupValues[1]
        val covered = tests.any { (path, text) ->
            TEST_OF_MODULE.find(path)?.groupValues?.get(1) == module && provesIdentity(text)
        }
        return if (covered) {
            emptyList()
        } else {
            listOf(
                "integrations/dialects/$module ships $builderPath with no byte-identity canary: no running test in " +
                    "that module is named \"$CANARY\" and asserts that one build and the same build with " +
                    "`compact = true` are equal as text. The canary is what actually proves a compaction is built " +
                    "like a turn — it compares the two request bodies byte for byte, so it catches a reshaping " +
                    "anywhere in the builder's call graph. Without it this dialect's prompt cache can go to zero " +
                    "with every test green",
            )
        }
    }

    /** Whether [source] holds the canary as a test that runs and compares the whole compaction with the whole turn. */
    private fun provesIdentity(source: String): Boolean {
        if (CANARY !in source) return false
        val scopes = KotlinScopes(source)
        return scopes.functions.any { test ->
            val runs = ACTIVE_TEST.containsMatchIn(test.annotations) && !SKIPPED_TEST.containsMatchIn(test.annotations)
            test.name == CANARY && runs && ASSERT_EQUALS.findAll(scopes.code)
                .any { it.range.first in test.body && comparesBuilds(scopes, scopes.arguments(it.range.last)) }
        }
    }

    /** Whether the first two of [arguments] are one build's text, once as a turn and once as a compaction. */
    private fun comparesBuilds(scopes: KotlinScopes, arguments: List<IntRange>): Boolean {
        val builds = arguments.take(2).mapNotNull { buildText(scopes, it) }
        return builds.size == 2 && builds.count { COMPACT_ARGUMENT in it } == 1 &&
            builds.map { COMPACT_DROPPED.replace(it, "") }.distinct().size == 1
    }

    /** The build that [argument] names, as written where it is bound, or null when it is no whole request's text. */
    private fun buildText(scopes: KotlinScopes, argument: IntRange): String? {
        val (name, rest) = WHOLE_REQUEST.matchEntire(scopes.text(argument).trim())?.destructured ?: return null
        val init = scopes.resolve(name, argument.first)?.init ?: return null
        val build = scopes.text(init).filterNot { it.isWhitespace() } + rest
        return build.takeIf { it.endsWith(".toString()") }
    }

    /** [source] with comments blanked, and each `compact = opts.compact` that is an argument of TurnMeta with them. */
    private fun withoutHandoffs(source: String): String {
        val scopes = KotlinScopes(source)
        val code = StringBuilder(KotlinText.blankComments(source))
        COMPACT_HANDOFF.findAll(scopes.code).filter { handoff ->
            val open = scopes.openerOf(handoff.range.first)
            open >= 0 && scopes.operandBefore(open)?.name == "TurnMeta"
        }.forEach { code.setRange(it.range.first, it.range.last + 1, " ".repeat(it.value.length)) }
        return code.toString()
    }

    private fun shapingProblems(rel: String, source: String): List<String> {
        val code = KotlinText.stripComments(source)
        val problems = mutableListOf<String>()
        FORBIDDEN.filter { code.contains(it) }.forEach { token ->
            problems += "$rel names `$token` — a compact-only reshaping of the request. The compaction must be " +
                "built EXACTLY like a turn: same model, same tools, same tool_choice, same effort"
        }
        KotlinText.splitLines(withoutHandoffs(source)).forEachIndexed { index, line ->
            if (COMPACT_READ.containsMatchIn(line)) {
                problems += "$rel:${index + 1} reads the compact flag while building the request — `${line.trim()}`. " +
                    "The flag reaches TurnMeta for the RESPONSE side only; a builder that branches on it is " +
                    "shaping the request, which moves the cache prefix from token zero"
            }
        }
        return problems
    }
}

class CompactionIsATurnLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `every dialect builds a compaction exactly like a turn - CX-02`() {
        val main = KotlinText.kotlinFiles(map).associate { f -> KotlinText.rel(map, f) to f.readText() }
        val tests = KotlinText.kotlinFiles(map, "src/test").associate { f -> KotlinText.rel(map, f) to f.readText() }
        val problems = CompactionIsATurn.audit(main, tests)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "COMPACTION IS A TURN (CX-02) violated:\n  - ")
        }
    }

    @Test
    fun `a dialect that ships a builder with no canary is reported, and an empty sweep refuses`() {
        assertEquals(emptyList<String>(), CompactionIsATurn.audit(MAIN, TESTS))
        assertEquals(1, CompactionIsATurn.audit(MAIN, emptyMap()).size)
        // Only a test that runs and compares the two whole bodies is a canary.
        val canary = TESTS.getValue(TEST_PATH)
        mapOf(
            "another test" to canary.replace(CompactionIsATurn.CANARY, "builds a request"),
            "a commented one" to canary.lines().joinToString("\n") { "// $it" },
            "an empty one" to "@Test\nfun `${CompactionIsATurn.CANARY}`() {}\n",
            "no test at all" to canary.replace("@Test\n", ""),
            "a disabled one" to canary.replace("@Test\n", "@Disabled\n@Test\n"),
            "a turn against itself" to canary.replace("compact = true", "compact = false"),
            "one field of each" to canary.replace(".toString()", ".model.toString()"),
        ).forEach { (what, test) ->
            assertEquals(1, CompactionIsATurn.audit(MAIN, mapOf(TEST_PATH to test)).size, "$what is no canary")
        }
        assertHit(
            CompactionIsATurn.audit(MAIN + (OTHER_BUILDER to "class OtherRequestBuilder"), TESTS),
            "integrations/dialects/newdialect",
        ) { "a NEW dialect's builder is named the day it lands, which no hand-written map can do" }
        assertEquals(1, CompactionIsATurn.audit(emptyMap(), TESTS).size)
    }

    @Test
    fun `the token ban and the flag read are reported, but not the prose`() {
        FORBIDDEN_SAMPLES.forEach { token ->
            assertHit(CompactionIsATurn.audit(mapOf(BUILDER_PATH to "val x = $token(body)"), TESTS), token) {
                "`$token` in a builder must be RED"
            }
        }
        listOf(
            "if (opts.compact) instructions += DIRECTIVE",
            // The handoff to TurnMeta is the one exempt read: not a local copy, and not what shares its line.
            "val compact = opts.compact",
            "val meta = TurnMeta(compact = opts.compact); if (opts.compact) change()",
            "val body = RequestShape(compact = opts.compact)",
        ).forEach { read ->
            assertEquals(1, CompactionIsATurn.audit(mapOf(BUILDER_PATH to read), TESTS).size, read)
        }
        val handoffs = listOf("meta = TurnMeta(compact = opts.compact)", "meta = TurnMeta(\n    compact = compact,\n)")
        (handoffs + PROSE).forEach { allowed ->
            assertEquals(emptyList<String>(), CompactionIsATurn.audit(mapOf(BUILDER_PATH to allowed), TESTS), allowed)
        }
    }

    private companion object {
        const val BUILDER_PATH =
            "integrations/dialects/openai-chat/src/main/kotlin/splice/dialect/chat/ChatRequestBuilder.kt"
        const val TEST_PATH =
            "integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatRequestBuilderTest.kt"
        const val OTHER_BUILDER =
            "integrations/dialects/newdialect/src/main/kotlin/splice/dialect/new/NewRequestBuilder.kt"
        const val PROSE =
            "// every compact-only reshaping (withCompactDirective, if (opts.compact) ...) moved the prefix\n" +
                "val x = 1\n"
        val MAIN = mapOf(BUILDER_PATH to "val body = buildTurn(opts)\n")
        val TESTS = mapOf(
            TEST_PATH to """
                @Test
                fun `${CompactionIsATurn.CANARY}`() {
                    val turn = build(body)
                    val compaction = build(body, compact = true)
                    assertEquals(turn.toString(), compaction.toString())
                }
            """.trimIndent(),
        )
        val FORBIDDEN_SAMPLES = listOf("withCompactDirective", "compactAwareSystem", "compactEffortPin")
    }
}
