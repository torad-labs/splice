// NEW: the bounded, redacted tail of the scratch daemon's output the boot canary prints when the candidate fails
// to become healthy. The scratch config carries no secrets; redaction and a size bound keep an unexpected message
// from being echoed whole.
package splice.app.cli

import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

private const val TAIL_BYTES = 8192L
private const val TAIL_MAX_LINES = 4
private const val TAIL_LINE_CHARS = 240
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
            val start = maxOf(0L, length - TAIL_BYTES)
            val size = (length - start).coerceAtMost(TAIL_BYTES).toInt()
            RandomAccessFile(path.toFile(), "r").use { file ->
                file.seek(start)
                val bytes = ByteArray(size)
                val read = file.read(bytes)
                if (read <= 0) "" else String(bytes, 0, read, Charsets.UTF_8)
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
