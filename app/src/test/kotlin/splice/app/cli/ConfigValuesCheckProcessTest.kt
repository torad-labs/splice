// `splice check-config` on values the daemon could not use, run as the installed command runs it: a child JVM on the
// app's main class. Each is refused at its own key, and the same file with values that work passes.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path

class ConfigValuesCheckProcessTest {
    private data class Ran(val exit: Int, val said: String)

    private fun checked(tmp: Path, text: String): Ran {
        val home = Files.createDirectories(tmp.resolve("home"))
        val config = tmp.resolve("splice.toml")
        Files.writeString(config, text.trimIndent() + "\n")
        val said = tmp.resolve("check.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "check-config",
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(said.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            put("SPLICE_CONFIG", config.toString())
        }
        return Ran(builder.start().waitFor(), Files.readString(said))
    }

    private fun refused(tmp: Path, text: String): String {
        val ran = checked(tmp, text)
        assertEquals(CONFIG_REFUSED_EXIT, ran.exit, ran.said)
        return ran.said
    }

    private fun pool(url: String, health: String) = """
        [providers.box]
        dialect = "openai-chat"
        local = false
        auth = { kind = "api-key", env = "BOX_KEY" }

        [[providers.box.models]]
        id = "demo-1"
        context_window = 200000

        [[providers.box.upstreams]]
        name = "one"
        url = "$url"

        [[providers.box.upstreams]]
        name = "two"
        url = "http://gpu-two.invalid/v1"
        health_path = "$health"
    """

    @Test
    fun `a pool server on no usable port and a health path that is no path are refused`(@TempDir tmp: Path) {
        val said = refused(tmp, pool(url = "http://gpu-one.invalid:99999/v1", health = "/health%ZZ"))
        assertTrue("upstreams[0].url must be the server's API root" in said, said)
        assertTrue("upstreams[1].health_path must be a path" in said, said)

        val usable = checked(tmp, pool(url = "http://gpu-one.invalid:8080/v1", health = "/ready%20now"))
        assertEquals(0, usable.exit, usable.said)
    }

    @Test
    fun `text after a desktop value is refused, and a comment after it is not`(@TempDir tmp: Path) {
        val said = refused(tmp, "[desktop]\ncode_launcher = 'native' junk")
        assertTrue("desktop.code_launcher (line 2)" in said, said)

        val commented = checked(tmp, "[desktop]\ncode_launcher = 'native' # no managed launcher here")
        assertEquals(0, commented.exit, commented.said)
    }

    @Test
    fun `a reason that ends like another one is still said`(@TempDir tmp: Path) {
        val said = refused(tmp, "[capabilities.note]\nmyextra = 1\nextra = 2")
        assertTrue("myextra is not a key a capability has" in said, said)
        assertTrue("; extra is not a key a capability has" in said, said)
    }

    @Test
    fun `a quoted key is read by its own quotes, a literal one as it stands and a basic one with its escapes`(
        @TempDir tmp: Path,
    ) {
        val said = refused(
            tmp,
            """
            [server]
            listen = "127.0.0.1:${TestPorts.reserve()}"

            [server.aliases]
            '/a\\b' = "door"
            "/c\td" = "door"
            """,
        )
        assertTrue("""'/a\\b' must be one path segment""" in said, said)
        assertTrue("'/c\td' must be one path segment" in said, said)
    }

    @Test
    fun `a reference price that is no amount and a domain on two teams are refused`(@TempDir tmp: Path) {
        val said = refused(
            tmp,
            """
            [server]
            listen = "127.0.0.1:${TestPorts.reserve()}"

            [server.reference]
            input_usd_per_mtok = nan
            cached_usd_per_mtok = 0
            output_usd_per_mtok = inf

            [server.teams]
            by_domain = { "Team.example" = "core", "team.example" = "field", "a.example" = "x", "A.example" = "x" }
            """,
        )
        assertTrue("reference.input_usd_per_mtok must be a price" in said, said)
        assertTrue("reference.output_usd_per_mtok must be a price" in said, said)
        assertTrue("cached_usd_per_mtok" !in said, said)
        assertTrue("gives 'team.example' more than one team" in said, said)
        assertTrue("'a.example'" !in said, "two spellings that agree are no conflict: $said")
    }
}
