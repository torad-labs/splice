package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.app.daemon.ConfigPreflight
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val SECRET = "OPERATOR_VALUE_MUST_NOT_LEAVE_FILE"

/** The preflight a replacing install asks the NEW jar before it stops the running daemon: this build's boot
 *  findings against the person's own splice.toml, read-only. */
class ConfigPreflightTest {
    private fun run(root: Path, text: String?): Pair<Int, String> {
        val config = root.resolve("splice.toml")
        if (text != null) Files.writeString(config, text.trimIndent() + "\n")
        val lines = mutableListOf<String>()
        val env = EnvReader { name -> if (name == "SPLICE_CONFIG") config.toString() else null }
        return ConfigPreflight(env) { line: String -> lines += line }.check() to lines.joinToString("\n")
    }

    @Test
    fun `only an exact agreement or a previously off part permits the restart`(@TempDir root: Path) {
        val path = root.resolve("splice.toml")
        val read = ConfigPreflight(EnvReader { if (it == "SPLICE_CONFIG") path.toString() else null })
        Files.writeString(path, "[providers.one]\nca_file = true\n[providers.two]\nca_file = true\n")
        val need = checkNotNull(read.restart(emptyList(), setOf("providers.one")))
        assertEquals(setOf("providers.one", "providers.two"), need.losing.map { it.part }.toSet())
        assertNull(read.restart(need.losing, emptySet()))
        assertNull(read.restart(emptyList(), need.losing.map { it.part }.toSet()))
    }

    private val demo = """
        [providers.demo]
        dialect = "openai-chat"
        base_url = "https://demo.invalid"
        auth = { kind = "api-key", env = "DEMO_KEY" }
        [door.selector_aliases]
        "claude-one--" = "demo"
        [providers.demo.extra_headers]
        x_probe = "$SECRET"
        [heads.one]
        provider = "demo"
        port = 3101
        discovery_prefix = "claude-one--"
        pinned_model = "m"
    """

    @Test
    fun `a splice toml with one finding exits 3 and names the key and line, never a value`(@TempDir root: Path) {
        val (code, said) = run(root, demo.replace("provider = \"demo\"", "provider = \"missing\""))

        assertEquals(CONFIG_REFUSED_EXIT, code)
        // The line of the head's own `provider = "missing"`, counted in the file as written.
        val line = Files.readAllLines(root.resolve("splice.toml")).indexOf("provider = \"missing\"") + 1
        assertTrue(said.contains("splice: off: heads.one (line $line):"), said)
        assertFalse(said.contains(SECRET), "no value reaches the report")
    }

    @Test
    fun `a clean splice toml exits 0 and says nothing`(@TempDir root: Path) {
        val (code, said) = run(root, demo)

        assertEquals(0, code)
        assertEquals("", said)
    }

    /** upgrade-compat: a 0.6.4 head that still holds its provider's window and prefix is no refusal: the check exits 0,
     *  so an upgrade goes on, and says each value to move with the verb that moves it. */
    @Test
    fun `a 0 6 4 head holding its provider's values exits 0 and says each one as a warning`(@TempDir root: Path) {
        val legacy = demo.replace("[door.selector_aliases]\n        \"claude-one--\" = \"demo\"\n", "")
            .replace("pinned_model = \"m\"", "pinned_model = \"m\"\ncontext_window = 150000")
        val (code, said) = run(root, legacy)

        assertEquals(0, code, said)
        assertTrue(said.contains("warning: heads.one.discovery_prefix"), said)
        assertTrue(said.contains("warning: heads.one.context_window"), said)
        assertTrue(said.contains("splice check-config --fix"), said)
        assertFalse(said.contains(SECRET) || said.contains("150000"), "no value reaches the report: $said")
    }

    @Test
    fun `a dangling symlink for splice toml exits 3, because boot refuses it`(@TempDir root: Path) {
        Files.createSymbolicLink(root.resolve("splice.toml"), root.resolve("dotfiles-gone.toml"))
        val (code, said) = run(root, null)

        assertEquals(CONFIG_REFUSED_EXIT, code)
        assertTrue(said.contains("splice.toml cannot be read"), said)
    }

    /** The console's Restart asks this in the running daemon, whose sockets the next one is handed. `check-config` asks
     *  about the file alone: it runs in a shell, which was handed none. */
    @Test
    fun `a restart is refused when the next daemon would refuse the sockets systemd holds`(@TempDir root: Path) {
        val config = Files.writeString(root.resolve("splice.toml"), demo.trimIndent() + "\n")
        val handed = mapOf(
            "SPLICE_CONFIG" to config.toString(),
            "SPLICE_STATE_DIR" to root.resolve("state").toString(),
            "LISTEN_PID" to ProcessHandle.current().pid().toString(),
            "LISTEN_FDS" to "1",
        )
        val refusal = ConfigPreflight(EnvReader(handed::get)).restart(emptyList(), emptySet())?.reason.orEmpty()

        assertTrue(refusal.contains("LISTEN_FDNAMES is missing"), refusal)
        assertTrue(refusal.contains("`splice restart` from a terminal"), refusal)
        val clean = ConfigPreflight(EnvReader((handed - "LISTEN_PID")::get))
        assertNull(clean.restart(emptyList(), emptySet()))
    }

    @Test
    fun `no splice toml at all exits 0, and the check writes nothing`(@TempDir root: Path) {
        val (code, said) = run(root, null)

        assertEquals(0, code)
        assertEquals("", said)
        assertFalse(Files.exists(root.resolve("splice.toml")), "a preflight never materializes the starter")
    }
}
