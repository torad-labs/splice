// NEW: NF-04's architecture half — splice.upstream.retry.RetryAfter is the ONE Retry-After parser
// (ported from the nf_04_retry_after_date_form wall's second-parser leg, restructure PR 6 §2.7).
//
// WHY THIS EXISTS. V4-100 found MuseRefresh carrying its own private copy of both RFC 7231 forms —
// a mirror no wall read, so its seconds/date ordering and its past-date clamp were free to drift
// from the real parser with nothing noticing. The parser's own contract is pinned in
// upstream's RetryAfterTest; this law is the other half: nobody else may re-derive it.
//
// DENOMINATOR, FROM THE SOURCE (§24). Every production Kotlin file of every module the BUILD
// declares, walked through KotlinText.kotlinFiles. A file is in scope when it MENTIONS the header
// (any spelling); it violates when it also carries a token only a parser carries: the RFC 7231
// date formatter, the digit-only seconds guard (either polarity), or the leading-zero
// normaliser. Comments are stripped first: a comment naming the formatter is prose, not a parser.
//
// A FILE THAT ONLY DELEGATES may use a date formatter for something else. When every mention of the
// header is a hand-over to RetryAfter, a marker counts only in a declaration that hands over the
// header or that such a declaration reaches by name in the same file: a second parse of the same
// value stays red, an unrelated timestamp beside it does not. Any other mention grades the whole file.
//
// THE ANCHOR REFUSES VACUITY. The one parser must itself carry every marker. If it stops — the
// parse was rewritten and the markers no longer describe a parser — a mirror elsewhere could not
// be recognised either, so the law fails BY NAME instead of grading nothing.
package splice.quality

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

internal object RetryAfterSingleParser {
    const val PARSER_IN_UPSTREAM = "splice/upstream/retry/RetryAfter.kt"

    private val HEADER_MENTION = Regex("Retry-After|retry_after|retryAfter", RegexOption.IGNORE_CASE)
    private val PARSER_MARKERS = listOf(
        Regex("RFC_1123_DATE_TIME"),
        Regex("it\\s+!?in\\s+'0'\\.\\.'9'"),
        Regex("trimStart\\('0'\\)\\s*\\.ifEmpty"),
    )

    private val HAND_OVER = Regex("\\b(?:RetryAfter(?:\\(\\))?|retryAfter)\\s*\\??\\.\\s*retryAfterMs\\s*\\(")
    private val PARSER_NAMED =
        Regex("\\bimport splice\\.upstream\\.retry\\.RetryAfter\\b|\\bval retryAfter = RetryAfter\\(\\)")

    /** [text] without the calls that hand the header to the one parser, arguments included, and without the names
     *  that only make it available. */
    private fun withoutHandOvers(text: String): String {
        val rest = StringBuilder(text)
        for (call in HAND_OVER.findAll(text)) {
            val end = KotlinText.closeParen(text, call.range.last) ?: continue
            for (i in call.range.first..end) rest.setCharAt(i, ' ')
        }
        return PARSER_NAMED.replace(rest, "")
    }

    /** What of [text] could parse the header: all of it, unless every mention is a hand-over; then the declarations
     *  that hand it over and the ones they reach by name. */
    private fun parsingText(text: String): String {
        if (markersIn(text).isEmpty() || HEADER_MENTION.containsMatchIn(withoutHandOvers(text))) return text
        val file = KotlinPsi.psi.createFile(text)
        val declarations = PsiTreeUtil.findChildrenOfType(file, KtNamedDeclaration::class.java)
            .filter { it is KtNamedFunction || it is KtProperty }
        val reached = declarations.filter { HEADER_MENTION.containsMatchIn(it.text) }.toMutableSet()
        do {
            val next = declarations.filter { it !in reached && reached.any { from -> names(from.text, it.name) } }
            reached += next
        } while (next.isNotEmpty())
        return reached.joinToString("\n") { it.text }
    }

    private fun markersIn(text: String): List<Regex> = PARSER_MARKERS.filter { it.containsMatchIn(text) }

    private fun names(text: String, name: String?): Boolean =
        name != null && Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(text)

    /** Audit over repository-relative path -> COMMENT-STRIPPED source. Pure, so every refusal is
     *  provable against synthetic input. */
    fun audit(sources: Map<String, String>, parserRel: String): List<String> {
        val parser = sources[parserRel]
            ?: return listOf(
                "$parserRel: missing — the one parser anchors this law's markers, and a law that cannot " +
                    "see it must not pass",
            )
        val problems = mutableListOf<String>()
        val anchored = PARSER_MARKERS.count { it.containsMatchIn(parser) }
        if (anchored != PARSER_MARKERS.size) {
            problems += "$parserRel: carries $anchored of ${PARSER_MARKERS.size} parser markers — the markers no " +
                "longer describe the parser they anchor, so a mirror elsewhere could not be recognised; " +
                "re-derive the markers before trusting this law"
        }
        for ((rel, text) in sources.toSortedMap()) {
            if (rel == parserRel || !HEADER_MENTION.containsMatchIn(text)) continue
            val markers = markersIn(parsingText(text)).map { it.pattern }
            if (markers.isNotEmpty()) {
                problems += "SECOND PARSER: $rel parses the Retry-After header itself " +
                    "(${markers.joinToString(", ")}) — splice.upstream.retry.RetryAfter is the ONE parser; call it, " +
                    "do not re-derive it"
            }
        }
        return problems
    }
}

class RetryAfterSingleParserLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `splice upstream retry RetryAfter is the one Retry-After parser - NF-04`() {
        val sources = KotlinText.kotlinFiles(map).associate { file ->
            KotlinText.rel(map, file) to KotlinText.stripComments(file.readText())
        }
        val parserFile = File(map.mainSources(":integrations-upstream"), RetryAfterSingleParser.PARSER_IN_UPSTREAM)
        val parserRel = KotlinText.rel(map, parserFile)
        val problems = RetryAfterSingleParser.audit(sources, parserRel)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "RETRY-AFTER SINGLE PARSER (NF-04) violated:\n  - ")
        }
    }

    @Test
    fun `the law can actually fail - each marker, the anchor, and the out-of-scope file`() {
        assertEquals(
            emptyList<String>(),
            RetryAfterSingleParser.audit(COMPLIANT, PARSER),
            "compliant tree must be GREEN",
        )

        // Three variants of the same class: one marker each, in a file that names the header.
        for ((label, body) in MIRRORS) {
            val hits = RetryAfterSingleParser.audit(COMPLIANT + ("app/src/main/kotlin/Mirror.kt" to body), PARSER)
            assertHit(hits, "Mirror.kt") { "a mirror carrying the $label marker must be RED by name" }
        }

        // A parser token in a file that never names the header is out of scope: the class is
        // "re-deriving THIS header", not "using a date formatter".
        val unrelated =
            COMPLIANT + ("core/src/main/kotlin/Clock.kt" to "val f = DateTimeFormatter.RFC_1123_DATE_TIME\n")
        assertEquals(
            emptyList<String>(),
            RetryAfterSingleParser.audit(unrelated, PARSER),
            "an unrelated formatter user is GREEN",
        )

        // Handing the header over and formatting an unrelated date in one file is no second parser...
        val clock = "core/src/main/kotlin/Clock.kt"
        assertEquals(
            emptyList<String>(),
            RetryAfterSingleParser.audit(COMPLIANT + (clock to DELEGATES_AND_STAMPS), PARSER),
            "a delegator with an unrelated formatter is GREEN",
        )
        // ...but parsing the same value again is, in the function that hands it over or behind a helper.
        for ((label, body) in SECOND_LOOKS) {
            assertHit(RetryAfterSingleParser.audit(COMPLIANT + (clock to body), PARSER), "Clock.kt") {
                "a delegator that parses the header again $label must be RED"
            }
        }

        // A marker that survives only in a comment was stripped before this audit ever saw it —
        // the live test strips; the pure audit grades what it is handed.
        val stripped = COMPLIANT + ("app/src/main/kotlin/Delegator.kt" to KotlinText.stripComments(COMMENTED_MIRROR))
        assertEquals(
            emptyList<String>(),
            RetryAfterSingleParser.audit(stripped, PARSER),
            "a marker in a comment is prose",
        )

        assertHit(RetryAfterSingleParser.audit(COMPLIANT - PARSER, PARSER)) {
            "a missing parser must be RED"
        }
        val hollow = COMPLIANT + (PARSER to "class RetryAfter { fun retryAfterMs(h: String?): Long? = null }\n")
        assertHit(RetryAfterSingleParser.audit(hollow, PARSER)) {
            "an unanchored parser must be RED"
        }
    }

    private companion object {
        const val PARSER = "integrations/upstream/src/main/kotlin/splice/upstream/retry/RetryAfter.kt"
        val COMPLIANT: Map<String, String> = mapOf(
            PARSER to """
                class RetryAfter {
                    fun retryAfterMs(value: String): Long? = value.toLongOrNull()?.takeIf { it >= 0 } ?: oversized(value)
                    private fun oversized(value: String): Long? {
                        if (value.any { it !in '0'..'9' }) return null
                        return value.trimStart('0').ifEmpty { "0" }.toLongOrNull()
                    }
                    private fun httpDateMs(value: String): Long? =
                        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                }
            """.trimIndent(),
            "app/src/main/kotlin/Delegator.kt" to """
                val ms = RetryAfter().retryAfterMs(response.headers["Retry-After"])
            """.trimIndent(),
        )
        val MIRRORS: List<Pair<String, String>> = listOf(
            "date formatter" to "val h = headers[\"Retry-After\"]\n" +
                "val at = ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME)\n",
            "digit guard (reject)" to "val h = headers[\"retry_after\"]\nif (h.any { it !in '0'..'9' }) return null\n",
            "digit guard (accept)" to "val retryAfter = h\nif (h.all { it in '0'..'9' }) return h.toLong()\n",
            "leading-zero normaliser" to "val retryAfterS = raw.trimStart('0').ifEmpty { \"0\" }\n",
        )
        const val DELEGATES_AND_STAMPS = "fun wait(header: String) = RetryAfter().retryAfterMs(header)\n" +
            "fun stamp() = DateTimeFormatter.RFC_1123_DATE_TIME\n"
        val SECOND_LOOKS: List<Pair<String, String>> = listOf(
            "in the same function" to "fun wait(h: String) = RetryAfter().retryAfterMs(h) ?: " +
                "ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME)\n",
            "behind a helper" to "fun wait(h: String) = RetryAfter().retryAfterMs(h) ?: again(h)\n" +
                "fun again(h: String) = ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME)\n",
        )
        const val COMMENTED_MIRROR = """
            // Retry-After is parsed by RetryAfter (RFC_1123_DATE_TIME lives there, not here).
            val ms = RetryAfter().retryAfterMs(h)
        """
    }
}
