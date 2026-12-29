package splice.app.retire

// head-catalog (gw-retire): restoring puts back exactly what was retired. A backup whose stored copy is no longer what
// its manifest recorded is named, and nothing in the head's folder is written from it.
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
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val STATE = """{"theme":"dark","additionalModelOptionsCache":[]}"""
private const val ASK = """{"heads":["${RetirementRig.COMMAND}"]}"""

class RestoreDamagedBackupTest {
    @Test
    fun `a damaged copy in the backup is named and nothing is restored from it`(@TempDir root: Path) = testApplication {
        val rig = seeded(root)
        application { routing { rig.mount.register(this) } }
        val retired = rig.ask(client, "retire", ASK)
        assertTrue(retired.ok, "${retired.said}")
        val state = rig.folder.resolve(".claude.json")
        val left = state.readText()
        val stored = rig.backups.resolve(RetirementRig.HEAD).listDirectoryEntries().single()
            .resolve("folder/.claude.json")
        stored.writeText("")

        val restored = rig.ask(client, "restore", ASK)

        assertFalse(restored.ok, "${restored.said}")
        assertTrue(restored.said.any { stored.toString() in it }, "the damaged copy is named: ${restored.said}")
        assertEquals(left, state.readText(), "what the folder holds is not written over")
        assertFalse(Files.exists(rig.folder.resolve("settings.json")), "nothing is put back in part")
    }

    @Test
    fun `a sound backup puts each file back with its bytes and mode, and leaves nothing beside it`(
        @TempDir root: Path,
    ) = testApplication {
        val rig = seeded(root)
        application { routing { rig.mount.register(this) } }
        val before = held(rig.folder)
        assertTrue(rig.ask(client, "retire", ASK).ok)
        assertFalse(before == held(rig.folder), "retiring took splice's files out")

        val restored = rig.ask(client, "restore", ASK)

        assertTrue(restored.ok, "${restored.said}")
        assertEquals(before, held(rig.folder))
    }

    private fun seeded(root: Path): RetirementRig {
        val rig = RetirementRig(root)
        rig.folder.resolve("settings.json").writeText("""{"env":{"X":"1"}}""")
        rig.folder.resolve(".claude.json").writeText(STATE)
        val readable = PosixFilePermissions.fromString("rw-r--r--")
        rig.folder.listDirectoryEntries().forEach { Files.setPosixFilePermissions(it, readable) }
        return rig
    }

    /** Every file in [folder] by name, with its mode and text. */
    private fun held(folder: Path): Map<String, String> = folder.listDirectoryEntries().associate {
        "${it.fileName}" to "${PosixFilePermissions.toString(Files.getPosixFilePermissions(it))} ${it.readText()}"
    }
}
