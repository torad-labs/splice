// NEW: CW-9 — raw-mode entry is only legal inside TerminalMode.raw (ported from
// checks/config/terminal-restore-bracketed.ts, restructure PR 6).
//
// THE CLASS. A wizard that leaves the terminal raw with echo off is strictly worse than no wizard,
// because the damage outlives the process. TerminalMode.raw is the restoring bracket: capture,
// enter, try/finally restore, shutdown hook. This law closes the class so a widget cannot invoke
// stty on its own or enter raw outside that bracket.
//
// SCOPE. Kotlin sources of splice.terminal under :integrations-terminal's src/main/kotlin, where the
// prompt toolkit moved from :app's splice.app.cli.prompt (2026-09-23, LAYOUT-01). Tests are out of
// scope — they inject SttyCommand and never talk to a real tty.
//
// DENOMINATOR. Every .kt file in that directory on disk. Zero files, or a missing package
// directory, is a FAILURE, not a pass. There is no allowlist and no exemption table.
//
// PARSE. The compiler's own syntax tree (KotlinPsi). This is not a substring grep: stty in a comment
// does not count; the command string "stty" does.
//
// VIOLATIONS, failed BY NAME:
//   1. the string "stty" in any file other than TerminalMode.kt
//   2. the string "-icanon" (the raw-mode entry flags) outside the body of TerminalMode.raw —
//      including in TerminalMode.kt itself if it is not inside fun raw
package splice.quality

import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object TerminalRestore {
    const val TERMINAL_MODULE = ":integrations-terminal"
    const val PROMPT_PACKAGE = "splice/terminal"
    const val TERMINAL_MODE = "TerminalMode.kt"
    private const val STTY = "stty"
    private const val RAW_FLAG = "-icanon"

    fun checkFile(name: String, source: String): List<String> =
        PsiTreeUtil.findChildrenOfType(KotlinPsi.psi.createFile(source), KtStringTemplateExpression::class.java)
            .flatMap { literal -> problemsFor(name, literal, KotlinText.lineOf(source, literal.textRange.startOffset)) }

    /** The violations one string literal carries: a stray stty, a raw-mode flag outside the bracket. */
    private fun problemsFor(name: String, literal: KtStringTemplateExpression, line: Int): List<String> {
        val value = literal.entries.joinToString("") { it.text }
        val inTerminalMode = name == TERMINAL_MODE
        val problems = mutableListOf<String>()
        if (value == STTY && !inTerminalMode) {
            problems += "$name:$line: stty invocation outside $TERMINAL_MODE"
        }
        val bracketed = inTerminalMode && insideRaw(literal)
        if (value == RAW_FLAG && !bracketed) {
            problems += "$name:$line: raw-mode entry (-icanon) is not inside TerminalMode.raw"
        }
        return problems
    }

    /** Whether [literal] stands in the body of a `fun raw`, at any depth. */
    private fun insideRaw(literal: KtStringTemplateExpression): Boolean =
        generateSequence(literal.parent) { it.parent }.filterIsInstance<KtNamedFunction>()
            .filter { it.name == "raw" }
            .mapNotNull { it.bodyExpression }
            .any { body -> PsiTreeUtil.isAncestor(body, literal, false) }

    /** The prompt package's .kt files, sorted by name; null when the directory is missing. */
    fun promptFiles(promptDir: File): List<File>? {
        if (!promptDir.isDirectory) return null
        return promptDir.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty().sortedBy { it.name }
    }

    /** Every violation under [promptDir], naming files relative to [root]. Empty means GREEN. */
    fun checkTree(promptDir: File, promptRel: String, root: File): List<String> {
        val files = promptFiles(promptDir) ?: return listOf("prompt package missing: $promptRel")
        if (files.isEmpty()) return listOf("scanned zero files under $promptRel")
        val problems = mutableListOf<String>()
        for (path in files) {
            val rel = path.relativeTo(root).invariantSeparatorsPath
            val source = runCatching { path.readText() }.getOrElse { exc ->
                problems += "$rel: unreadable ($exc)"
                continue
            }
            problems += checkFile(path.name, source)
        }
        return problems
    }
}

class TerminalRestoreLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `raw-mode entry is only legal inside TerminalMode raw - CW-9`() {
        val promptDir = File(map.mainSources(TerminalRestore.TERMINAL_MODULE), TerminalRestore.PROMPT_PACKAGE)
        val promptRel = promptDir.relativeTo(map.root).invariantSeparatorsPath
        val problems = TerminalRestore.checkTree(promptDir, promptRel, map.root)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "TERMINAL RESTORE (CW-9) violated:\n  - ")
        }
    }

    // The red proof, out of tree: an empty tree refuses to pass vacuously; an unbracketed stty is
    // RED naming its file; the compliant TerminalMode alone is GREEN.
    @Test
    fun `the law can actually fail - CW-9`(@TempDir root: File) {
        val promptDir = File(root, "integrations/terminal/src/main/kotlin/${TerminalRestore.PROMPT_PACKAGE}")
        val promptRel = "integrations/terminal/src/main/kotlin/${TerminalRestore.PROMPT_PACKAGE}"
        val missing = TerminalRestore.checkTree(promptDir, promptRel, root)
        assertEquals(listOf("prompt package missing: $promptRel"), missing)
        promptDir.mkdirs()
        val empty = TerminalRestore.checkTree(promptDir, promptRel, root)
        assertEquals(listOf("scanned zero files under $promptRel"), empty)
        File(promptDir, TerminalRestore.TERMINAL_MODE).writeText(COMPLIANT_TERMINAL)
        val bad = File(promptDir, "LooseStty.kt").apply { writeText(VIOLATION) }
        val red = TerminalRestore.checkTree(promptDir, promptRel, root)
        assertEquals(2, red.size, "a stray stty and an unbracketed raw flag: $red")
        assertTrue(red.all { it.startsWith("LooseStty.kt:5:") }) { "both must name LooseStty.kt:5, got: $red" }
        bad.delete()
        assertEquals(
            emptyList<String>(),
            TerminalRestore.checkTree(promptDir, promptRel, root),
            "compliant TerminalMode-only tree must be GREEN",
        )
        // and a comment is prose, not an invocation
        File(promptDir, "Prose.kt").writeText(
            "package splice.terminal\n// stty -icanon is what TerminalMode.raw does\ninternal object Prose\n",
        )
        assertEquals(
            emptyList<String>(),
            TerminalRestore.checkTree(promptDir, promptRel, root),
            "stty in a comment does not count",
        )
        `a quote character before the command does not hide it - CW-9`()
        `only the body of raw itself may enter raw mode - CW-9`()
    }

    private fun `a quote character before the command does not hide it - CW-9`() {
        val source = "internal fun go() {\n    val quote = '\"'\n    run(\"stty\")\n}\n"
        val hits = TerminalRestore.checkFile("Loose.kt", source)
        assertEquals(listOf("Loose.kt:3: stty invocation outside TerminalMode.kt"), hits)
    }

    private fun `only the body of raw itself may enter raw mode - CW-9`() {
        val beside = mapOf(
            "after an expression-bodied raw" to "fun raw() = Unit\nfun loose() { run(\"-icanon\") }\n",
            "on the line of a string in raw" to "\nfun raw() { run(\"ok\") }; fun loose() { run(\"-icanon\") }\n",
        )
        beside.forEach { (label, source) ->
            val hits = TerminalRestore.checkFile(TerminalRestore.TERMINAL_MODE, source)
            val loose = "TerminalMode.kt:2: raw-mode entry (-icanon) is not inside TerminalMode.raw"
            assertEquals(listOf(loose), hits, label)
        }
    }

    private companion object {
        const val COMPLIANT_TERMINAL = """
package splice.terminal
internal class TerminalMode {
    fun <T> raw(block: () -> T): T {
        stty.run(listOf("stty", "-g"))
        stty.run(listOf("stty", "-icanon", "-echo", "min", "1", "time", "0"))
        return block()
    }
}
"""

        const val VIOLATION = """
package splice.terminal
internal class LooseStty {
    fun go() {
        ProcessBuilder(listOf("stty", "-icanon", "-echo")).start()
    }
}
"""
    }
}
