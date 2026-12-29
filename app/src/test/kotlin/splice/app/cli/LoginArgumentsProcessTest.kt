// `splice login`'s options run as the installed command runs them: a child JVM on the app's main class. An option typed
// where `--label` wants a name is a forgotten name, so the command prints its usage and signs nobody in.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path

private const val USAGE_EXIT = 2

class LoginArgumentsProcessTest {
    private data class Ran(val exit: Int, val stderr: String)

    private fun login(tmp: Path, vararg args: String): Ran {
        val home = Files.createDirectories(tmp.resolve("home"))
        val errors = tmp.resolve("login.err")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "login",
            *args,
        ).directory(tmp.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errors.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            // A port nothing listens on: a login that is asked for finds no daemon.
            put("SPLICE_CONTROL_PORT", TestPorts.reserve().toString())
        }
        return Ran(builder.start().waitFor(), Files.readString(errors))
    }

    @Test
    fun `an option where the label should be prints the usage and signs nobody in`(@TempDir tmp: Path) {
        val ran = login(tmp, "claude-splice", "--label", "--discard")

        assertEquals(USAGE_EXIT, ran.exit, ran.stderr)
        assertTrue(ran.stderr.startsWith("usage: splice ["), ran.stderr)
    }

    @Test
    fun `a named label beside --discard is asked of the daemon`(@TempDir tmp: Path) {
        val ran = login(tmp, "claude-splice", "--label", "work", "--discard")

        assertEquals(1, ran.exit, "no daemon answers here: ${ran.stderr}")
        assertTrue(!ran.stderr.startsWith("usage:"), ran.stderr)
    }
}
