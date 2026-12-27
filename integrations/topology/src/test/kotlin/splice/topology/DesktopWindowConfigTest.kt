// splice.toml's `[desktop]` table (issue #791): the Code-tab windows parse as written onto the topology the
// daemon boots, and a window that cannot run refuses boot at its own key, every fault listed at once.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.desktop.DesktopConfig
import java.nio.file.Path

class DesktopWindowConfigTest {
    @TempDir lateinit var directory: Path

    private fun read(toml: String): ConfigRead = ConfigFindings.read(toml, directory)

    private fun refusedAt(toml: String): List<String> =
        assertInstanceOf(ConfigRead.Refused::class.java, read(toml)).findings.map { it.path }.sorted()

    @Test
    fun `no desktop table reads with unset optional windows instead of hardcoded defaults`() {
        val ready = assertInstanceOf(ConfigRead.Ready::class.java, read("[daemon]\ncontrol_port = 3096\n"))
        assertEquals(DesktopConfig(codeWindow = null, codeWindow1m = null), ready.topology.desktop)
    }

    @Test
    fun `a desktop table parses as written, one key at a time`() {
        val both = assertInstanceOf(
            ConfigRead.Ready::class.java,
            read("[desktop]\ncode_window = 320000\ncode_window_1m = 640000\n"),
        )
        assertEquals(DesktopConfig(codeWindow = 320_000, codeWindow1m = 640_000), both.topology.desktop)
        val bigOnly = assertInstanceOf(ConfigRead.Ready::class.java, read("[desktop]\ncode_window_1m = 640000\n"))
        assertEquals(DesktopConfig(codeWindow = null, codeWindow1m = 640_000), bigOnly.topology.desktop)
        // The same reading the loader's plain parse gives, which other readers boot from.
        assertEquals(640_000L, TopologyLoader.parse("[desktop]\ncode_window_1m = 640000\n").desktop.codeWindow1m)
    }

    @Test
    fun `the door's Claude Code folder parses as written, absolute or under the home`() {
        val home = assertInstanceOf(
            ConfigRead.Ready::class.java,
            read("[desktop]\ncode_config_dir = \"~/.claude-door\"\n"),
        )
        assertEquals(DesktopConfig(codeConfigDir = "~/.claude-door"), home.topology.desktop)
        val absolute = assertInstanceOf(
            ConfigRead.Ready::class.java,
            read("[desktop]\ncode_window = 320000\ncode_config_dir = \"/srv/door claude\"\n"),
        )
        assertEquals(DesktopConfig(codeWindow = 320_000, codeConfigDir = "/srv/door claude"), absolute.topology.desktop)
    }

    @Test
    fun `a Claude Code folder that is no anchored path refuses boot at its key`() {
        assertEquals(listOf("desktop.code_config_dir"), refusedAt("[desktop]\ncode_config_dir = \"claude-door\"\n"))
        assertEquals(listOf("desktop.code_config_dir"), refusedAt("[desktop]\ncode_config_dir = \"\"\n"))
        assertEquals(listOf("desktop.code_config_dir"), refusedAt("[desktop]\ncode_config_dir = 7\n"))
    }

    @Test
    fun `only known launchers are accepted and native cannot ignore a configured folder`() {
        for (choice in listOf("auto", "native", "managed")) {
            assertInstanceOf(ConfigRead.Ready::class.java, read("[desktop]\ncode_launcher = \"$choice\""))
        }
        for (bad in listOf("true", "1", "\"off\"", "\"\"")) {
            assertEquals(listOf("desktop.code_launcher"), refusedAt("desktop.code_launcher = $bad"))
        }
        val conflict = "[desktop]\ncode_launcher = \"native\"\ncode_config_dir = \"~/.work\""
        assertEquals(listOf("desktop.code_launcher"), refusedAt(conflict))
        val group = "[desktop]\ncode_launcher = \"native\"\nseat_group = \"tools\""
        assertEquals(listOf("desktop.code_launcher"), refusedAt(group))
    }

    @Test
    fun `the seat group parses as written, and a name seatd would refuse refuses boot at its key`() {
        val named = assertInstanceOf(ConfigRead.Ready::class.java, read("[desktop]\nseat_group = \"crew_7-b\"\n"))
        assertEquals(DesktopConfig(seatGroup = "crew_7-b"), named.topology.desktop)
        val bad = listOf("Crew", "crew b", "-crew", "crew--b", "crew.b", "", "a".repeat(65)).map { "\"$it\"" } + "7"
        for (name in bad) {
            assertEquals(listOf("desktop.seat_group"), refusedAt("[desktop]\nseat_group = $name\n"), name)
        }
    }

    @Test
    fun `a window of zero or below refuses boot at its key`() {
        assertEquals(listOf("desktop.code_window"), refusedAt("[desktop]\ncode_window = 0\n"))
        assertEquals(listOf("desktop.code_window"), refusedAt("[desktop]\ncode_window = -1\n"))
        assertEquals(listOf("desktop.code_window_1m"), refusedAt("[desktop]\ncode_window_1m = 0\n"))
    }

    @Test
    fun `a big window below the explicit standard window refuses boot`() {
        assertEquals(
            listOf("desktop.code_window_1m"),
            refusedAt("[desktop]\ncode_window = 500000\ncode_window_1m = 400000\n"),
        )
        val largeSingle = assertInstanceOf(ConfigRead.Ready::class.java, read("[desktop]\ncode_window = 2000000\n"))
        assertEquals(DesktopConfig(codeWindow = 2_000_000, codeWindow1m = null), largeSingle.topology.desktop)
        assertEquals(2_000_000L, largeSingle.topology.desktop.millionVariantBar)
    }

    @Test
    fun `a window that is no whole number refuses boot at its key`() {
        assertEquals(listOf("desktop.code_window"), refusedAt("[desktop]\ncode_window = \"320000\"\n"))
        assertEquals(listOf("desktop.code_window_1m"), refusedAt("[desktop]\ncode_window_1m = 640000.5\n"))
        assertEquals(listOf("desktop.code_window"), refusedAt("[desktop]\ncode_window = true\n"))
    }

    @Test
    fun `a key written twice or a desktop table opened twice refuses boot, as TOML forbids both`() {
        assertEquals(
            listOf("desktop.code_window"),
            refusedAt("[desktop]\ncode_window = 320000\ncode_window = 640000\n"),
        )
        val reopened = "[desktop]\ncode_window = 320000\n[daemon]\ncontrol_port = 3096\n" +
            "[desktop]\ncode_window_1m = 640000\n"
        assertEquals(listOf("desktop"), refusedAt(reopened))
    }

    @Test
    fun `every fault in the table is listed at once, an unknown key among them`() {
        val toml = "[desktop]\ncode_window = 0\ncode_window_1m = \"wide\"\nchat_window = 100000\n"
        assertEquals(
            listOf("desktop.chat_window", "desktop.code_window", "desktop.code_window_1m"),
            refusedAt(toml),
        )
    }
}
