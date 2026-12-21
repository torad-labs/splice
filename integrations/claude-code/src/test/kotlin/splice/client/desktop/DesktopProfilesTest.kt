// Verifies which Desktop folders setup and MCP sync reach: ordering before the cap, and an unusable XDG setting.
package splice.client.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class DesktopProfilesTest {
    private fun envOf(vararg entries: Pair<String, String>): EnvReader {
        val map = entries.toMap()
        return EnvReader { map[it] }
    }

    @Test
    fun `the cap keeps the first eligible profiles by name, not the first the directory lists`(@TempDir tmp: Path) {
        val root = Files.createDirectories(tmp.resolve("config"))
        // Created in reverse so an unordered listing is unlikely to hand them back by name.
        val names = (9 downTo 0).map { "desktop-$it" }
        names.forEach { Files.createDirectories(root.resolve(it).resolve("Claude-3p")) }
        Files.createDirectories(root.resolve("a-not-a-desktop"))
        Files.createFile(root.resolve("b-a-file"))

        val found = DesktopProfiles(envOf(), "Linux", home = tmp, baseDir = root).gatewayProfiles(3)

        assertEquals(
            listOf("desktop-0", "desktop-1", "desktop-2").map { root.resolve(it).resolve("Claude-3p") },
            found,
        )
    }

    @Test
    fun `folders that are not Desktops do not use up the cap`(@TempDir tmp: Path) {
        val root = Files.createDirectories(tmp.resolve("config"))
        (0..4).forEach { Files.createDirectories(root.resolve("a-plain-$it")) }
        Files.createDirectories(root.resolve("z-desktop").resolve("Claude-3p"))

        val found = DesktopProfiles(envOf(), "Linux", home = tmp, baseDir = root).gatewayProfiles(1)

        assertEquals(listOf(root.resolve("z-desktop").resolve("Claude-3p")), found)
    }

    @Test
    fun `the primary profile is listed first and does not count toward the cap`(@TempDir tmp: Path) {
        val root = Files.createDirectories(tmp.resolve("config"))
        Files.createDirectories(root.resolve("Claude-3p"))
        Files.createDirectories(root.resolve("work").resolve("Claude-3p"))

        val found = DesktopProfiles(envOf(), "Linux", home = tmp, baseDir = root).gatewayProfiles(1)

        assertEquals(listOf(root.resolve("Claude-3p"), root.resolve("work").resolve("Claude-3p")), found)
    }

    @Test
    fun `an XDG_CONFIG_HOME the filesystem cannot spell falls back to dot config`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val env = envOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to "/tmp/bad\u0000xdg")

        val profiles = DesktopProfiles(env, "Linux")

        assertEquals(home.resolve(".config"), profiles.base)
        assertEquals(home.resolve(".config/Claude-3p"), profiles.gateway)
    }
}
