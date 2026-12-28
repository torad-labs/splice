package splice.mcp.sources

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ProcTableTest {
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a server subtree includes the wrapper child but not an unreadable parent`(@TempDir proc: Path) {
        Files.writeString(Files.createDirectory(proc.resolve("11")).resolve("stat"), "11 (sh) S 1")
        Files.writeString(Files.createDirectory(proc.resolve("12")).resolve("stat"), "12 (a) S 1) R\t11 8")
        Files.writeString(Files.createDirectory(proc.resolve("13")).resolve("stat"), "13 (other) S bad 11")
        val table = ProcTable(proc)
        assertEquals(listOf(11L, 12L), table.subtree(11))
        assertEquals(setOf(11L, 12L), table.pids)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a child whose command name is not UTF-8 text stays in its server subtree`(@TempDir proc: Path) {
        Files.writeString(Files.createDirectory(proc.resolve("11")).resolve("stat"), "11 (sh) S 1")
        Files.write(
            Files.createDirectory(proc.resolve("12")).resolve("stat"),
            "12 (caf\u00e9) S 11 8".toByteArray(Charsets.ISO_8859_1),
        )
        assertEquals(listOf(11L, 12L), ProcTable(proc).subtree(11))
    }
}
