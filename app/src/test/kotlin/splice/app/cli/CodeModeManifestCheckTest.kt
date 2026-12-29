// A build whose code-mode host manifest is damaged, asked by the command the installer runs before it makes a jar live:
// `splice check-code-mode`, a child JVM on the app's main class. The damage is an unfinished Unicode escape, which
// java.util.Properties refuses with an IllegalArgumentException. The preflight answers for it as for any host it cannot
// use, with the reason and the exit code the installer reads, and does not end on a stack trace.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val NATIVE_FOLDER = "splice/codemode/native"
private const val PREFLIGHT_SECONDS = 120L

class CodeModeManifestCheckTest {

    @Test
    fun `the installer's question is answered on a build whose host manifest is damaged`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val config = Files.createDirectories(home.resolve(".config").resolve("splice")).resolve("splice.toml")
        Files.writeString(
            config,
            """
            [providers.codex]
            dialect = "openai-responses"
            base_url = "https://chatgpt.com/backend-api/codex"
            auth = { kind = "chatgpt-oauth" }
            """.trimIndent(),
        )
        val output = tmp.resolve("check.out")
        val builder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Duser.home=$home",
            "-cp",
            listOf(damagedManifests(tmp), System.getProperty("java.class.path")).joinToString(File.pathSeparator),
            "splice.app.MainKt",
            "check-code-mode",
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().apply {
            keys.removeIf { key -> key.startsWith("SPLICE_") || key.startsWith("XDG_") }
            put("HOME", home.toString())
        }

        val process = builder.start()
        try {
            assertTrue(process.waitFor(PREFLIGHT_SECONDS, TimeUnit.SECONDS), "the preflight did not end")
        } finally {
            process.destroyForcibly()
        }

        val said = Files.readString(output)
        assertEquals(3, process.exitValue(), said)
        val reason = "Bundled native host manifest is malformed"
        assertTrue("splice: this build cannot run code mode on this machine: $reason." in said, said)
    }

    /** A classpath entry with a damaged manifest for every platform this build pins a host for. */
    private fun damagedManifests(tmp: Path): Path {
        val entry = tmp.resolve("damaged")
        val platforms = checkNotNull(javaClass.classLoader.getResource("$NATIVE_FOLDER/platforms")).readText()
        platforms.lines().map(String::trim).filter(String::isNotEmpty).forEach { platform ->
            val folder = Files.createDirectories(entry.resolve(NATIVE_FOLDER).resolve(platform))
            Files.writeString(folder.resolve("host.properties"), "protocolVersion=1\nrelease=\\uZZZZ\n")
        }
        return entry
    }
}
