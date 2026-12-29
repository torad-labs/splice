// The launcher carries every word and folder name whole, and sourcing it starts nothing. Runs the shipped script under
// plain sh, as a machine without bash does; the one Java it starts here is a stand-in that writes its arguments down.
package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val SOURCED = "SPLICE_LAUNCH_FUNCTIONS_ONLY=1; . \"\$SHIM\"; "

class ShimWordsTest {
    @TempDir
    lateinit var home: Path

    private val shim: String = requireNotNull(System.getProperty("splice.launchShim")) { "splice.launchShim unset" }

    private data class Ran(val exit: Int, val output: String)

    private fun run(command: List<String>, env: Map<String, String> = emptyMap()): Ran {
        val output = home.resolve("output")
        val builder = ProcessBuilder(command).directory(home.toFile())
            .redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("TMUX") }
            put("HOME", home.toString())
            put("SHIM", shim)
            putAll(env)
        }
        val process = builder.start()
        val ended = process.waitFor(30, TimeUnit.SECONDS)
        if (!ended) process.destroyForcibly().waitFor()
        assertTrue(ended, "the launcher did not finish: ${Files.readString(output)}")
        return Ran(process.exitValue(), Files.readString(output))
    }

    private fun sourced(script: String, vararg words: String): String {
        val ran = run(listOf("sh", "-c", SOURCED + script, "sh", *words))
        assertEquals(0, ran.exit, ran.output)
        return ran.output
    }

    @Test
    fun `the supervisor gets back the words it was started with`() {
        val words = arrayOf("/share/splice.jar\n", "it's here", "", "two\nlines\n\n")
        val script = "eval \"set -- \$(quote_words \"\$@\")\"; for word in \"\$@\"; do printf '%s|' \"\$word\"; done"
        assertEquals(words.joinToString("|", postfix = "|"), sourced(script, *words))
    }

    @Test
    fun `a missing relative folder is absent, not looked for without end`() {
        assertEquals("absent", sourced("path_state missing/.splice/state"))
    }

    @Test
    fun `a folder name with a line end stays one line of curl's configuration`() {
        assertEquals(
            "data-urlencode = \"cwd=/a\\nb\\r \\\"c\\\"\"\n",
            sourced("relay_field \"cwd=\$1\"", "/a\nb\r \"c\""),
        )
    }

    @Test
    fun `sourcing it as splice or for a login defines its functions and starts nothing`() {
        listOf("splice", "claude-made-up").forEach { head ->
            val env = mapOf("SPLICE_HEAD" to head, "SPLICE_JAR" to home.resolve("no.jar").toString())
            val ran = run(listOf("sh", "-c", "set -- login; $SOURCED printf sourced"), env)
            assertEquals(Ran(0, "sourced"), ran, head)
        }
    }

    @Test
    fun `a command's own login starts Java with the options every other command gets`() {
        val started = home.resolve("started")
        val java = home.resolve("java")
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$started'\n")
        check(java.toFile().setExecutable(true))
        val env = mapOf(
            "SPLICE_HEAD" to "claude-made-up",
            "SPLICE_JAR" to Files.createFile(home.resolve("splice.jar")).toString(),
            "SPLICE_JAVA" to java.toString(),
            "SPLICE_CLI_JVM_OPTS" to "-Xmx128m",
        )

        val ran = run(listOf("sh", shim, "login", "--label", "work"), env)

        assertEquals(0, ran.exit, ran.output)
        val login = Files.readAllLines(started).last()
        assertTrue("-Xmx128m" in login, login)
        assertTrue(login.endsWith("login claude-made-up --label work"), login)
    }
}
