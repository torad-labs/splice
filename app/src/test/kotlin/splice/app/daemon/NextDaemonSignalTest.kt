// #523: a daemon asks the launcher that started it for the next daemon with one signal, and says whether it went. The
// launcher here is a real shell that notes each signal it takes, and the daemon side a child JVM it started. The first
// `kill` fails, as one does on a machine out of processes: the next ask has to send the signal, not report the failed one.
package splice.app.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.SHIM_VERSION
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val ASKS = 3

/** The daemon side: asks its launcher for the next daemon [ASKS] times and prints each answer. */
internal object NextDaemonAsker {
    @JvmStatic
    fun main(args: Array<String>) {
        val launcher = Launcher(Generations(EnvReader { if (it == SPLICE_GENERATIONS) SHIM_VERSION else null }))
        repeat(ASKS) { println("asked ${launcher.startNext()}") }
    }
}

class NextDaemonSignalTest {
    @Test
    fun `a signal that did not go is sent by the next ask, and one that went is not sent twice`(@TempDir tmp: Path) {
        val taken = tmp.resolve("taken")
        val failed = tmp.resolve("failed-once")
        script(
            tmp.resolve("bin/kill"),
            """
            if [ ! -e "$failed" ]; then : > "$failed"; exit 1; fi
            kill "$@"
            """,
        )
        val java = "${System.getProperty("java.home")}/bin/java"
        val launcher = script(
            tmp.resolve("launcher"),
            """
            trap 'echo taken >> "$taken"' HUP
            PATH="${tmp.resolve("bin")}:${'$'}PATH" "$java" ${NextDaemonAsker::class.java.name} &
            daemon=$!
            while kill -0 "${'$'}daemon" 2>/dev/null; do wait "${'$'}daemon"; done
            """,
        )
        val builder = ProcessBuilder(launcher.toString()).redirectError(ProcessBuilder.Redirect.INHERIT)
        builder.environment()["CLASSPATH"] = System.getProperty("java.class.path")
        val process = builder.start()
        val said = process.inputStream.bufferedReader().readLines().filter { it.startsWith("asked ") }
        process.waitFor()

        assertEquals(listOf("asked false", "asked true", "asked true"), said)
        assertEquals(1, if (taken.exists()) taken.readLines().size else 0, "the launcher took one signal")
    }

    private fun script(file: Path, body: String): Path {
        Files.createDirectories(file.parent)
        file.writeText("#!/bin/sh\n${body.trimIndent()}\n")
        return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
    }
}
