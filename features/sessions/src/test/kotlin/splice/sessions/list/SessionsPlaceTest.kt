// NEW: Dec 29, 2026: the working folder on a `splice sessions` row, for four processes that run, registered as Claude
// Code registers them under the home the environment names. Only the home folder itself, and what is in it, reads `~`.
package splice.sessions.list

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.process.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path

// The row cuts a longer folder to its end.
private const val SHOWN_CHARS = 48

class SessionsPlaceTest {
    @Test
    fun `only the home folder and what is in it are shortened`(@TempDir home: Path) {
        val folders = mapOf(
            "at-home" to "$home",
            "in-home" to "$home/work",
            "beside" to "${home}na/work",
            "deeper" to "/mnt$home/work",
        )
        val registered = Files.createDirectories(home.resolve(".claude").resolve("sessions"))
        val running = folders.keys.associateWith { ProcessRunner().anchor() }
        try {
            for ((name, process) in running) {
                val row = """{"pid":${process.pid()},"name":"$name","status":"idle","cwd":"${folders[name]}"}"""
                Files.writeString(registered.resolve("${process.pid()}.json"), row)
            }
            val vars = mapOf("HOME" to "$home", "SPLICE_CONFIG" to "$home/absent.toml")
            val out = mutableListOf<String>()
            SessionsCommand(TerminalOutput(out::add), TerminalOutput {}).sessions(EnvReader { vars[it] })

            assertEquals("~", place(out, "at-home"))
            assertEquals("~/work", place(out, "in-home"))
            assertEquals("${home}na/work".takeLast(SHOWN_CHARS), place(out, "beside"))
            assertEquals("/mnt$home/work".takeLast(SHOWN_CHARS), place(out, "deeper"))
        } finally {
            running.values.forEach { it.destroyForcibly() }
        }
    }

    /** The folder at the end of [name]'s row, without the mark of a cut one and the terminal's colors. */
    private fun place(out: List<String>, name: String): String =
        out.single { name in it && "SendMessage" !in it }.substringAfterLast(" · ")
            .replace(Regex("\u001b\\[[0-9;]*m"), "").removePrefix("…")
}
