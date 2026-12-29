// Every knob's LIVENESS is documented where the operator reads it, and the marker is derived from the
// flag rather than remembered.
//
// WHY THIS EXISTS. `Knob.restartRequired` decides what /api/config answers for a knob: a knob
// without the flag is reported `live`, which tells an operator that a PATCH reaches the running
// daemon. The example config they are told to copy says the same thing in prose, with a `HOT`
// marker on the knob's line. This law pairs the two. It takes its denominator and the flag from
// [KnobKeysDocumented.parseKnobs], the knob-keys law's own parser, so the two cannot disagree.
//
// THE RULE, both directions. A knob WITHOUT restartRequired must carry `HOT`, as a word of the line's
// trailing comment, on at least one line that documents it. A knob WITH the flag must carry it on NONE.
// At least one, not every, because a knob may be documented more than once — maxInflight appears in an
// account example and again under a head — and a per-head override lives in splice.toml, which is parsed
// once at start and never re-read, so `HOT` on that line would be the opposite of true.
//
// NOT CAUGHT: whether the marker's own explanation is accurate (prose is not machine-checkable),
// whether the knob is live in FACT rather than by its flag (that is Knob.kt's honesty note, counted
// by hand against the readers), and a marker in a third file.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object KnobLivenessDocumented {
    const val MARKER = "HOT"

    private val MARKED = Regex("(?<![\\w-])$MARKER(?![\\w-])")
    private val QUOTED = Regex("\"[^\"]*\"")

    /** The trailing comment of every line of [text] that documents [key] in either operator spelling, live or
     *  commented: what follows the first `#` after the value. */
    private fun comments(key: String, text: String): List<String> {
        val token = KnobKeysDocumented.keyToken(key)
        return text.lines().mapNotNull { line ->
            token.find(line)?.let { line.substring(it.range.last + 1).replace(QUOTED, "").substringAfter('#', "") }
        }
    }

    /** The marker problems for ONE knob, given the comment of every line that documents it. A key documented
     *  nowhere is the KEYS law's finding (V4-87), reported there by name; reporting it twice would make one fix
     *  read as two. */
    private fun markerProblems(knob: KnobKeysDocumented.KnobKey, comments: List<String>, surfaceRel: String): String? {
        val marked = comments.count { MARKED.containsMatchIn(it) }
        return when {
            comments.isEmpty() -> null
            !knob.restartRequired && marked == 0 ->
                "NOT MARKED LIVE: ${knob.key} (Knob.${knob.entry}) carries no restartRequired flag, so " +
                    "/api/config answers `live` for it — mark $MARKER on its line in $surfaceRel, or give the knob " +
                    "the flag if a running daemon does not in fact re-read it"
            knob.restartRequired && marked > 0 ->
                "MARKED LIVE BUT RESTART-ONLY: ${knob.key} (Knob.${knob.entry}) is flagged restartRequired, so " +
                    "/api/config answers `restart` for it, but $surfaceRel marks it $MARKER on $marked line(s) — " +
                    "drop the marker, or make the knob live and drop the flag in that same commit"
            else -> null
        }
    }

    fun audit(source: File, sourceRel: String, surface: File, surfaceRel: String): List<String> {
        val unreadable = when {
            !source.isFile -> "$sourceRel: missing — the knob enum IS the denominator, so its absence cannot pass"
            !surface.isFile -> "$surfaceRel: the example config cannot be read, so no marker in it can be checked"
            else -> null
        }
        if (unreadable != null) return listOf(unreadable)
        val (knobs, parseProblems) = KnobKeysDocumented.parseKnobs(source.readText(), sourceRel)
        val problems = parseProblems.toMutableList()
        if (knobs.isEmpty()) {
            problems += "$sourceRel: parsed 0 knob keys — refusing to pass vacuously over an empty denominator"
            return problems
        }
        val text = surface.readText()
        knobs.forEach { knob -> markerProblems(knob, comments(knob.key, text), surfaceRel)?.let { problems += it } }
        return problems
    }
}

class KnobLivenessDocumentedLawTest {
    private val map = ProjectMap.fromSystemProperties()

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `every knob's liveness is marked in the example config exactly as its flag says`() {
        val source = File(map.mainSources(":core"), KnobKeysDocumented.SOURCE_IN_CORE)
        val surface = File(map.root, KnobKeysDocumented.EXAMPLE_CONFIG)
        val problems = KnobLivenessDocumented.audit(
            source,
            KotlinText.rel(map, source),
            surface,
            KnobKeysDocumented.EXAMPLE_CONFIG,
        )
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "KNOB LIVENESS DOCUMENTED violated:\n  - ")
        }
    }

    @Test
    fun `a compliant tree is green, and a missing or wrong marker is reported by name`(@TempDir root: File) {
        with(KnobTree(root, KnobLivenessDocumented::audit)) {
            write(SOURCE, DOC)
            assertEquals(emptyList<String>(), audit())

            // The flag itself is the denominator, so it is read off the entry, not from a list here.
            assertEquals(
                listOf("port" to true, "maxInflight" to false, "effort" to true),
                KnobKeysDocumented.parseKnobs(SOURCE, "fixture").first.map { it.key to it.restartRequired },
            )

            write(SOURCE, DOC.replace("(HOT)", ""))
            val unmarked = audit()
            assertTrue(unmarked.any { it.contains("NOT MARKED LIVE") && it.contains("maxInflight") }, "$unmarked")

            // The marker is a word of the comment: another word that holds it is not one, nor is a value.
            write(SOURCE, DOC.replace("(HOT)", "(SNAPSHOT)").replace("8080", "HOT"))
            assertEquals(unmarked, audit())
            write(SOURCE, DOC.replace("(HOT)", "").replace("\"64\"", "\"HOT\""))
            assertEquals(unmarked, audit())

            write(SOURCE, DOC.replace("""port = "8080"""", """port = "8080" # (HOT)"""))
            val overmarked = audit()
            assertTrue(
                overmarked.any { it.contains("MARKED LIVE BUT RESTART-ONLY") && it.contains("port") },
                "$overmarked",
            )

            // A knob documented on two lines passes on ONE marker: the per-head line stays unmarked on
            // purpose, because splice.toml's layers are never re-read.
            write(SOURCE, "$DOC\n[heads.alt.overrides]\nmaxInflight = \"4\"\n")
            assertEquals(emptyList<String>(), audit(), "a second, unmarked line must not red a marked knob")

            // The flag is the entry's own argument, passed by name or by place, never text inside another one.
            write(TYPED_SOURCE, "port = \"8080\"\nnote = \"\"\n")
            val typed = audit()
            assertEquals(1, typed.size, "$typed")
            assertHit(typed, "NOT MARKED LIVE", "Knob.NOTE") { "quoted text must not set the flag" }
        }
    }

    private companion object {
        val SOURCE = """
            package splice.core.config
            public enum class Knob(
                public val key: String,
                public val kind: KnobKind,
                public val restartRequired: Boolean = false,
            ) {
                PORT("port", KnobKind.NUMBER, restartRequired = true),
                MAX_INFLIGHT("maxInflight", KnobKind.NUMBER),
                EFFORT("effort", KnobKind.STRING, restartRequired = true),
            }
        """.trimIndent()

        val TYPED_SOURCE = """
            package splice.core.config
            public enum class Knob(
                public val key: String,
                public val envNames: List<String>,
                private val typedDefault: KnobDefault,
                public val restartRequired: Boolean = false,
            ) {
                PORT("port", listOf(), KnobDefault.Count(1L), true),
                NOTE("note", listOf(), KnobDefault.Text("restartRequired = true")),
            }
        """.trimIndent()

        val DOC = """
            port = "8080"
            maxInflight = "64"  # requests in flight at once (HOT)
            effort = "medium"
        """.trimIndent()
    }
}
