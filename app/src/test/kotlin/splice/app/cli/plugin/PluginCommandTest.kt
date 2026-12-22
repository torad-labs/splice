package splice.app.cli.plugin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.plugin.SPLICE_PLUGIN_SENTINEL
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.daemonclient.command.VerbExit
import splice.launch.plugin.PluginCommand
import java.nio.file.Files
import java.nio.file.Path

class PluginCommandTest {
    @Test
    fun `splice plugin install, status, and uninstall work offline without a daemon`(@TempDir home: Path) {
        val unusedPort = TestPorts.reserve()
        val env = EnvReader { key ->
            when (key) {
                "HOME" -> home.toString()
                "SPLICE_CONTROL_PORT" -> unusedPort.toString()
                "SPLICE_STATE_DIR" -> home.resolve("state").toString()
                else -> null
            }
        }
        UserHome.within(home) {
            val out = mutableListOf<String>()
            val err = mutableListOf<String>()
            val cli = PluginCommand(env, { out += it }, { err += it })

            assertEquals(0, cli.run(listOf("status")))
            val expectedSkills = "Bundled skills: splice, splice-peer, splice-mods, splice-desktop-policy"
            assertTrue(out.any { expectedSkills in it })
            assertTrue(out.any { "not installed" in it })
            assertTrue(err.isEmpty(), err.toString())

            out.clear()
            assertEquals(0, cli.run(listOf("install")))
            val pluginDir = home.resolve(".claude/skills/splice")
            val agentsDir = home.resolve(".agents/skills")
            assertTrue(Files.isRegularFile(pluginDir.resolve(".claude-plugin/plugin.json")))
            assertTrue(Files.isRegularFile(pluginDir.resolve("skills/splice/SKILL.md")))
            assertTrue(Files.isRegularFile(pluginDir.resolve("skills/splice-mods/references/contract.ts")))
            assertTrue(Files.isRegularFile(agentsDir.resolve("splice/references/cli-and-api.md")))
            assertTrue(Files.isRegularFile(agentsDir.resolve("splice-desktop-policy/references/ccd-policy.json")))
            assertTrue(Files.isRegularFile(agentsDir.resolve("splice-peer/SKILL.md")))
            assertTrue(out.any { "/reload-plugins" in it }, out.toString())

            out.clear()
            assertEquals(0, cli.run(listOf("status")))
            assertEquals(5, out.count { ": installed (" in it }, out.toString())

            out.clear()
            assertEquals(0, cli.run(listOf("install")))
            assertTrue(out.any { "already up to date at $pluginDir" in it }, out.toString())

            out.clear()
            assertEquals(0, cli.run(listOf("uninstall")))
            assertFalse(Files.exists(pluginDir))
            assertFalse(Files.exists(agentsDir.resolve("splice")))
            assertFalse(Files.exists(agentsDir.resolve("splice-peer")))
            assertFalse(Files.exists(agentsDir.resolve("splice-mods")))
            assertFalse(Files.exists(agentsDir.resolve("splice-desktop-policy")))
            assertTrue(err.isEmpty(), err.toString())
        }
    }

    @Test
    fun `splice plugin show lists and prints all bundled skills offline`(@TempDir home: Path) {
        val env = EnvReader { key -> if (key == "HOME") home.toString() else null }
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cli = PluginCommand(env, { out += it }, { err += it })

        assertEquals(0, cli.run(listOf("show")))
        assertTrue(out.any { "splice, splice-peer, splice-mods, splice-desktop-policy" in it })

        listOf("splice", "splice-peer", "splice-mods", "splice-desktop-policy").forEach { name ->
            out.clear()
            assertEquals(0, cli.run(listOf("show", name)))
            assertTrue(SPLICE_PLUGIN_SENTINEL in out.last(), "$name missing sentinel")
            assertTrue("name: $name" in out.last(), "$name missing frontmatter")
        }
        assertTrue(err.isEmpty(), err.toString())
    }

    @Test
    fun `splice plugin supports custom --dir and rejects invalid arguments offline`(@TempDir root: Path) {
        val env = EnvReader { key -> if (key == "HOME") root.toString() else null }
        val customBase = root.resolve("custom-plugins")
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cli = PluginCommand(env, { out += it }, { err += it })

        assertEquals(0, cli.run(listOf("install", "--dir", customBase.toString())))
        val installed = customBase.resolve("splice")
        assertTrue(Files.isRegularFile(installed.resolve(".claude-plugin/plugin.json")))
        assertTrue(Files.isRegularFile(installed.resolve("skills/splice/SKILL.md")))
        assertTrue(Files.isRegularFile(installed.resolve("skills/splice-peer/SKILL.md")))
        assertTrue(Files.isRegularFile(installed.resolve("skills/splice-mods/SKILL.md")))
        assertTrue(Files.isRegularFile(installed.resolve("skills/splice-desktop-policy/SKILL.md")))

        assertEquals(0, cli.run(listOf("uninstall", "--dir=$customBase")))
        assertFalse(Files.exists(installed))
        assertTrue(err.isEmpty(), err.toString())

        assertEquals(VerbExit.BAD_USAGE, cli.run(emptyList()))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("bogus")))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("install", "--dir")))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("install", "--unknown")))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("status", "extra")))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("show", "does-not-exist")))
        assertEquals(VerbExit.BAD_USAGE, cli.run(listOf("show", "a", "b")))
        assertTrue(err.any { "unknown skill 'does-not-exist'" in it }, err.toString())
        assertTrue(err.any { it.startsWith("usage: splice plugin ") }, err.toString())
    }
}
