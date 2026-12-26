// Whether Desktop has been reopened is read off the revision its requests carry. `splice desktop off` takes the
// configuration that named one out, so a profile `splice launch claude-desktop` lays afterwards, which names none,
// counts as opened at its first request.
//
// Whether it has read its MCP servers is read off its model discovery, which it makes once as it starts.
package splice.desktop.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.desktop.DesktopCaller
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

class ReopenedAfterOffTest(@param:TempDir private val tmp: Path) {
    private val state = tmp.resolve("state")
    private val vars = mapOf(
        "HOME" to tmp.resolve("home").toString(),
        "XDG_CONFIG_HOME" to tmp.resolve("home/.config").toString(),
        "SPLICE_STATE_DIR" to state.toString(),
    )
    private val env = EnvReader { vars[it] }
    private val records = DesktopRecords(state.resolve("desktop.json")) {}
    private val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList())
    private val app = DesktopAppMode(records, library, DesktopPrograms(state, env))
    private val key = DesktopKey(state.resolve("desktop-key")) {}
    private val caller = DesktopCaller(key, records, log = {}, servers = { app.servers()?.names })

    @Test
    fun `Claude (Splice) launched after off counts as reopened at its first request`() {
        app.putIn(DOOR)
        assertNotNull(records.get().configRevision)
        app.takeOut(includeIsolated = true)

        library.isolated.putIn(SIDE_BY_SIDE_CONFIG_ID, DOOR, state.resolve("desktop-credential"), held = null)
        records.update { it.copy(on = true) }
        assertEquals(false, app.relaunched(), "off changed the configuration, and nothing has asked since")

        caller.appSeen(revision = null)
        assertEquals(true, app.relaunched())
    }

    @Test
    fun `a changed list of MCP servers waits for a reopen, which splice doctor says`() {
        app.putInIsolated(DOOR)
        records.update { it.copy(on = true) }
        val file = library.isolated.config.profiles.let { it.configIn(it.gateway) }
        Files.createDirectories(file.parent)
        fun look() = DesktopLook(StatePaths(baseOverride = state, envReader = env), env) {}.reading()

        Files.writeString(file, """{"mcpServers":{"notes":{"command":"notes"}}}""")
        caller.discovered(emptyList(), records.get().configRevision)
        assertTrue(look().said.endsWith("MCP servers: notes"), look().said)
        assertEquals(false, look().warn)

        Files.writeString(file, """{"mcpServers":{"notes":{"command":"notes"},"exa":{"command":"exa"}}}""")
        assertTrue(look().said.endsWith("MCP servers: notes, exa"), look().said)
        assertTrue("quit and reopen" in look().fix.orEmpty(), look().fix)
        caller.appSeen(records.get().configRevision)
        assertEquals(true, look().warn, "a turn of the Desktop open before reads no file")

        caller.discovered(emptyList(), records.get().configRevision)
        assertEquals(false, look().warn)
    }
}

private const val DOOR = "http://127.0.0.1:3096/door"
