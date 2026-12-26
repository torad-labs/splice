package splice.mods.run

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ModProcessTableTest {
    @Test
    fun `dead members leave the group but a malformed group invalidates the table`(@TempDir proc: Path) {
        val self = ProcessHandle.current()
        val pid = self.pid()
        val other = self.parent().orElseThrow().pid()
        val ownStat = Files.createDirectory(proc.resolve(pid.toString())).resolve("stat")
        val otherStat = Files.createDirectory(proc.resolve(other.toString())).resolve("stat")
        Files.writeString(ownStat, "$pid (mod) S $other 91")
        val table = ModProcessTable(osName = "Linux", procRoot = proc)
        Files.writeString(otherStat, "$other (runner) Z 1) R  1 91")
        assertEquals(mapOf(pid to 91L, other to 91L), table.groups())
        Files.writeString(otherStat, "$other (runner) R 1) Z 1 91")
        assertEquals(mapOf(pid to 91L), table.groups())
        Files.writeString(otherStat, "$other (runner) R 1 broken")
        assertNull(table.groups())
    }
}
