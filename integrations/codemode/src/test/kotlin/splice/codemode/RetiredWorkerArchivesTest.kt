package splice.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RetiredWorkerArchivesTest {
    @Test
    fun `the jars earlier releases pinned are removed and the rest of the state stays`(@TempDir root: Path) {
        val state = Files.createDirectory(root.resolve("state"))
        val installed = Files.writeString(root.resolve("splice.jar"), "installed")
        val owner = Files.createDirectories(state.resolve("worker-artifacts/101-1-0"))
        Files.createLink(owner.resolve("pinned.jar"), installed)
        Files.writeString(state.resolve("teams.json"), "{}")

        RetiredWorkerArchives(state).remove()
        RetiredWorkerArchives(state).remove() // the next start finds nothing to do

        assertFalse(Files.exists(state.resolve("worker-artifacts")))
        assertEquals("installed", Files.readString(installed))
        assertEquals("{}", Files.readString(state.resolve("teams.json")))
    }
}
