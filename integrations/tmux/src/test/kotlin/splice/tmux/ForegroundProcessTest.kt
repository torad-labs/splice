package splice.tmux

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ForegroundProcessTest {
    @Test
    fun `a suspended pane client is not the foreground owner and unknown is distinct`(@TempDir proc: Path) {
        val stat = Files.createDirectory(proc.resolve("57")).resolve("stat")
        assertNull(ForegroundProcess.inFront(57, proc))
        Files.writeString(stat, "57 (client) 1) S  12 56 12 77 56\n")
        assertEquals(true, ForegroundProcess.inFront(57, proc))
        Files.writeString(stat, "57 (client) 1) T 12 56 12 77 12\n")
        assertEquals(false, ForegroundProcess.inFront(57, proc))
        Files.writeString(stat, "57 (client) S 12 56 12 77 bad\n")
        assertNull(ForegroundProcess.inFront(57, proc))
    }
}
