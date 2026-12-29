// The steer mod is registered in two files Desktop owns. One whose plugin list has a shape splice does not know is left
// as it is, and the log says so.
package splice.desktop.steer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

class DesktopSteerModShapesTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `plugin lists of an unknown shape are left alone and named in the log`() {
        val org = Files.createDirectories(tmp.resolve("org"))
        val installed = Files.createDirectories(org.resolve("cowork_plugins")).resolve("installed_plugins.json")
        val settings = org.resolve("cowork_settings.json")
        Files.writeString(installed, """{"version":2,"plugins":["old"]}""")
        Files.writeString(settings, """{"enabledPlugins":["old"]}""")
        val logged = mutableListOf<String>()
        val state = tmp.resolve("state")

        DesktopSteerMod(StatePaths(baseOverride = state), SignedSteerPaths(state, tmp)) { logged += it }
            .layInOrg(org, emptyMap())

        assertEquals("""{"version":2,"plugins":["old"]}""", Files.readString(installed))
        assertEquals("""{"enabledPlugins":["old"]}""", Files.readString(settings))
        assertTrue(logged.any { "$installed" in it }, logged.toString())
        assertTrue(logged.any { "$settings" in it }, logged.toString())
    }
}
