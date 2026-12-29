// Which terminal launches load the mod that runs GPT's scripts: those on this daemon's own door, while a provider here
// runs Code Mode and `[daemon] client_scripts` leaves it on. A session on another machine's door must go without, since
// the mod asks this daemon for the script's steps and that machine holds them.
package splice.app.control.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.GATEWAY_BASE_URL
import splice.core.util.EnvReader
import splice.desktop.setup.ClientScriptMod
import splice.launch.LaunchRecipe
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val PORT = 4567
private const val DOOR = "http://127.0.0.1:$PORT/door"

class ClientScriptLaunchTest {
    @TempDir
    lateinit var tmp: Path

    private val state by lazy { tmp.resolve("state") }
    private val mod by lazy { state.resolve("splice-scripts") }
    private val logged = mutableListOf<String>()

    private fun argv(door: String, on: Boolean = true, codeMode: Boolean = true): List<String> {
        val scripts = ClientScriptMod(StatePaths(baseOverride = state, envReader = EnvReader { null }))
        val recipe = LaunchRecipe(mapOf(GATEWAY_BASE_URL to door), emptyList(), listOf("claude", "mcp", "list"))
        return ClientScriptLaunch(scripts, PORT, on, { codeMode }, { logged += it }).added(recipe).argv
    }

    @Test
    fun `a session on this door loads the mod, laid with this daemon's address, ahead of the person's words`() {
        val words = listOf("--allowedTools=mcp__splice-scripts__run", "--plugin-dir=$mod")
        assertEquals(listOf("claude") + words + listOf("mcp", "list"), argv(DOOR))
        val module = Files.readString(mod.resolve("hooks/register.ts"))
        assertTrue("'http://127.0.0.1:$PORT/hooks/scripts'" in module, module.take(900))
    }

    @Test
    fun `a state folder with a line break in its name still lays a module that parses`() {
        val folder = tmp.resolve("two\nlines")
        ClientScriptMod(StatePaths(baseOverride = folder, envReader = EnvReader { null })).lay(PORT)
        val module = Files.readAllLines(folder.resolve("splice-scripts/hooks/register.ts"))
        val named = module.single { it.startsWith("const AUTH_FILE = ") }
        assertTrue("""/two\nlines/""" in named && named.endsWith("'"), named)
    }

    @Test
    fun `another machine's door, no Code Mode provider or the switch off leaves the launch as it was`() {
        val plain = listOf("claude", "mcp", "list")
        val doors = listOf("http://devbox:4567/door", "http://127.0.0.1:$PORT/remote-door", "http://127.0.0.1:9/door")
        for (elsewhere in doors) {
            assertEquals(plain, argv(elsewhere), elsewhere)
        }
        assertEquals(plain, argv(DOOR, codeMode = false))
        assertEquals(plain, argv(DOOR, on = false))
        assertFalse(Files.exists(mod), "nothing is laid for a session that loads nothing")
    }

    @Test
    fun `a mod that cannot be written leaves the launch as it was, and the log says so`() {
        Files.createDirectories(state)
        Files.writeString(mod, "a file where the folder goes")
        assertEquals(listOf("claude", "mcp", "list"), argv(DOOR))
        assertTrue(logged.single().contains("without the script mod"), logged.toString())
    }
}
