package splice.app.retire

// head-catalog (gw-retire): a retirement or a restore that stops partway leaves the head whole or able to be finished.
// The file system refuses one write here, as a full or read-only disk does, and the same command is asked again after.
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val STATE = """{"theme":"dark","additionalModelOptionsCache":[]}"""
private const val ASK = """{"heads":["${RetirementRig.COMMAND}"]}"""

class RetireInterruptedTest {
    @Test
    fun `a head whose retirement cannot be recorded keeps its files`(@TempDir root: Path) = testApplication {
        val rig = seeded(root)
        application { routing { rig.mount.register(this) } }
        // The backups can be written and the record of what is retired cannot.
        Files.createDirectories(rig.backups)

        val refused = readOnly(rig.backups.parent) { rig.ask(client, "retire", ASK) }

        assertFalse(refused.ok, "${refused.said}")
        assertEquals("{}", rig.folder.resolve("settings.json").readText())
        assertEquals(STATE, rig.folder.resolve(".claude.json").readText())
        val again = rig.ask(client, "retire", ASK)
        assertTrue(again.ok, "${again.said}")
        assertFalse(Files.exists(rig.folder.resolve("settings.json")))
    }

    @Test
    fun `a restore that stopped partway finishes when asked again`(@TempDir root: Path) = testApplication {
        val rig = seeded(root)
        application { routing { rig.mount.register(this) } }
        assertTrue(rig.ask(client, "retire", ASK).ok)
        // The top files go back first; the command inside this folder then cannot.
        val commands = Files.createDirectories(rig.folder.resolve("commands"))
        val stopped = readOnly(commands) { rig.ask(client, "restore", ASK) }
        assertFalse(stopped.ok, "${stopped.said}")
        assertEquals(STATE, rig.folder.resolve(".claude.json").readText(), "it stopped after the top files")

        val again = rig.ask(client, "restore", ASK)

        assertTrue(again.ok, "${again.said}")
        assertEquals("login", commands.resolve("login.md").readText())
        assertEquals(STATE, rig.folder.resolve(".claude.json").readText())
    }

    private fun seeded(root: Path): RetirementRig {
        val rig = RetirementRig(root)
        rig.folder.resolve("settings.json").writeText("{}")
        rig.folder.resolve(".claude.json").writeText(STATE)
        Files.createDirectories(rig.folder.resolve("commands")).resolve("login.md").writeText("login")
        return rig
    }

    private suspend fun <T> readOnly(dir: Path, ask: suspend () -> T): T {
        val before = Files.getPosixFilePermissions(dir)
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"))
        return try {
            ask()
        } finally {
            Files.setPosixFilePermissions(dir, before)
        }
    }
}
