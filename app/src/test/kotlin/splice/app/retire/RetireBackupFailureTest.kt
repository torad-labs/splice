package splice.app.retire

// head-catalog (gw-retire): a retirement whose backup cannot be finished changes nothing. The backup holds the head's
// links as links, so taking a half-written backup away must take the links and never what they point at: a head's
// `agents` is a link to the person's own ~/.claude/agents.
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

class RetireBackupFailureTest {
    @Test
    fun `a backup that fails after a link was stored leaves the person's linked folder whole`(
        @TempDir root: Path,
    ) = testApplication {
        val rig = RetirementRig(root)
        val agents = Files.createDirectories(rig.home.resolve(".claude/agents"))
        agents.resolve("reviewer.md").writeText("mine")
        Files.createSymbolicLink(rig.folder.resolve("agents"), agents)
        // Stored after `agents`, and unreadable: the copy fails once the link is in the backup.
        val settings = rig.folder.resolve("settings.json")
        settings.writeText("{}")
        Files.setPosixFilePermissions(settings, PosixFilePermissions.fromString("---------"))
        application { routing { rig.mount.register(this) } }

        val answer = rig.ask(client, "retire", """{"heads":["${RetirementRig.COMMAND}"]}""")

        assertEquals(HttpStatusCode.OK, answer.status)
        assertEquals(false, answer.ok, "${answer.said}")
        assertEquals(listOf("reviewer.md"), agents.listDirectoryEntries().map { it.fileName.toString() })
        assertEquals("mine", agents.resolve("reviewer.md").readText())
        assertEquals(agents, Files.readSymbolicLink(rig.folder.resolve("agents")), "the head keeps its link")
        val left = rig.backups.resolve(RetirementRig.HEAD).listDirectoryEntries()
        assertEquals(emptyList<Path>(), left, "no half-written backup stays")
    }
}
