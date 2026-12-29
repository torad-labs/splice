// NEW: the bounded, redacted tail of the scratch daemon's output the boot canary prints when the candidate fails
// to become healthy. The scratch config carries no secrets; redaction and a size bound keep an unexpected message
// from being echoed whole.
package splice.app.cli

import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

// why: keep 8 KiB of the boot log tail so a failed candidate prints enough to diagnose without echoing a whole log.
private const val BOOT_LOG_TAIL_BYTES = 8192L

// why: print only the last four lines of the boot log tail.
private const val TAIL_MAX_LINES = 4

// why: cap each reported boot log line at 240 characters.
private const val TAIL_LINE_CHARS = 240

// what is printed when the whole tail is the end of one line.
private const val CUT_LINE = "(one line of over $BOOT_LOG_TAIL_BYTES bytes, not shown)"

private val SECRET = Regex(
    "(?i)(authorization\\s*[:=]\\s*(?:bearer\\s+|basic\\s+)?|bearer\\s+|" +
        "(?:api[_-]?key|token|password|secret)\\s*[:=]\\s*)\\S+",
)
private val KEY_SHAPE = Regex("\\bsk-[A-Za-z0-9_-]{10,}\\b")

internal class CanaryBootLog(private val said: TerminalOutput) {
    fun say(path: Path) {
        val text = readTail(path)
        if (text.isBlank()) return
        val lines = text.lines().map(String::trim).filter(String::isNotEmpty).takeLast(TAIL_MAX_LINES)
        lines.forEach { said.line("splice:   ${clean(it)}") }
    }

    private fun readTail(path: Path): String {
        if (!Files.isRegularFile(path)) return ""
        return try {
            val length = Files.size(path)
            val start = maxOf(0L, length - BOOT_LOG_TAIL_BYTES)
            val size = (length - start).coerceAtMost(BOOT_LOG_TAIL_BYTES).toInt()
            Files.newInputStream(path).use { input ->
                input.skipNBytes(start)
                val bytes = input.readNBytes(size)
                val text = String(bytes, Charsets.UTF_8)
                // a line cut at its start may have lost the word that marks a secret, so the redaction can't see it
                if (start == 0L) text else text.substringAfter('\n', CUT_LINE)
            }
        } catch (failure: IOException) {
            HandledFailures.record("cli.boot_canary.log_tail", failure)
            ""
        }
    }

    private fun clean(line: String): String =
        line.replace(SECRET) { "${it.groupValues[1]}[redacted]" }
            .replace(KEY_SHAPE, "[redacted]")
            .take(TAIL_LINE_CHARS)
}
