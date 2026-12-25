// How `splice desktop on` tells the person to open Claude (Splice): from Applications where its launcher is there, and
// by the command, with the reason, where it could not be installed.
package splice.desktop.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.desktop.record.DesktopRecords
import java.nio.file.Files
import java.nio.file.Path

class IsolatedLauncherWordsTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val state = tmp.resolve("state")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve(".config").toString()
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_SHARE_DIR" -> tmp.resolve("share").toString()
            "SPLICE_BIN_DIR" -> home.resolve(".local/bin").toString()
            "SPLICE_SYSTEM_ROOT" -> tmp.resolve("sysroot").toString()
            "PATH" -> "/usr/bin:/bin"
            else -> null
        }
    }
    private val app = DesktopAppMode(
        DesktopRecords(state.resolve("desktop.json")) {},
        DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux")),
        DesktopPrograms(state, env),
    )
    private val applications = home.resolve(".local/share/applications")

    @Test
    fun `a linked applications folder leaves the command alone to open it, and says why`() {
        Files.createDirectories(applications.parent)
        Files.createSymbolicLink(applications, Files.createDirectories(tmp.resolve("dotfiles/applications")))

        val linked = app.putInIsolated(DOOR)
        assertTrue(linked.startsWith("Open Claude (Splice) with `splice launch claude-desktop`"), linked)
        assertTrue("not in Applications (refusing non-directory applications root" in linked, linked)

        Files.delete(applications)
        val installed = app.putInIsolated(DOOR)
        assertEquals("Open Claude (Splice) in Applications (or `splice launch claude-desktop`)", installed)
        assertEquals(installed, app.putInIsolated(DOOR), "and again, with the launcher already there")
    }

    @Test
    fun `a launcher of the person's own at that name is left alone and named`() {
        val theirs = Files.createDirectories(applications).resolve("ai.torad.claude-splice.desktop")
        Files.writeString(theirs, "[Desktop Entry]\nName=Mine\n")

        val said = app.putInIsolated(DOOR)
        assertTrue("not in Applications (left existing user launcher untouched at $theirs)" in said, said)
        assertEquals("[Desktop Entry]\nName=Mine\n", Files.readString(theirs))
    }
}

private const val DOOR = "http://127.0.0.1:3096/door"
