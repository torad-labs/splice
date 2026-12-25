// Whether Desktop has been reopened is read off the revision its requests carry. `splice desktop off` takes the
// configuration that named one out, so a profile `splice launch claude-desktop` lays afterwards, which names none,
// counts as opened at its first request.
package splice.desktop.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.desktop.DesktopCaller
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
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
    private val caller = DesktopCaller(DesktopKey(state.resolve("desktop-key")) {}, records, log = {})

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
}

private const val DOOR = "http://127.0.0.1:3096/door"
