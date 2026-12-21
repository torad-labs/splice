package splice.mcp.harness

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class NativeCodexDaemonIdentityTest {
    @Test
    fun `a zero start tick in daemon metadata cannot identify a daemon`(@TempDir home: Path) {
        val metadata = Files.createDirectory(home.resolve("app-server-daemon")).resolve("daemon.pid")
        val reader = NativeCodexDaemonIdentityReader()
        Files.writeString(metadata, """{"pid":42,"processIdentity":{"bootId":"boot-a","startTicks":1}}""")
        assertEquals(NativeCodexDaemonIdentity(42, "boot-a", 1), reader.read(home))
        Files.writeString(metadata, """{"pid":42,"processIdentity":{"bootId":"boot-a","startTicks":0}}""")
        assertNull(reader.read(home))
    }

    @Test
    fun `only the same daemon birth on the same boot authorizes its socket`(@TempDir proc: Path) {
        Files.writeString(Files.createDirectories(proc.resolve("sys/kernel/random")).resolve("boot_id"), "boot-a\n")
        val stat = Files.createDirectory(proc.resolve("42")).resolve("stat")
        val prefix = "42 (codex) S 1) S 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21"
        Files.writeString(stat, "$prefix\t345 23\n")
        val reader = NativeCodexDaemonIdentityReader(proc)
        val daemon = NativeCodexDaemonIdentity(42L, "boot-a", 345L)
        assertTrue(reader.isCurrent(daemon))
        assertFalse(reader.isCurrent(daemon.copy(bootId = "boot-b")))
        Files.writeString(stat, "$prefix 346\n")
        assertFalse(reader.isCurrent(daemon))
        Files.writeString(stat, "$prefix bad\n")
        assertFalse(reader.isCurrent(daemon))
        Files.writeString(stat, "$prefix\n")
        assertFalse(reader.isCurrent(daemon))
    }
}
