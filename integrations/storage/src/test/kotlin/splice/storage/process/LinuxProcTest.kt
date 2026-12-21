package splice.storage.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView

class LinuxProcTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a parent reading cannot stand in for a complete identity or process group`() {
        val proc = LinuxProc(root)
        Files.writeString(Files.createDirectory(root.resolve("42")).resolve("stat"), "42 (with ) name) S 7")
        assertEquals(7L, proc.parent(42))
        assertThrows<IOException> { proc.stat(42) }
    }

    @Test
    fun `a missing PID or one that exited after enumeration has no identity`() {
        val proc = LinuxProc(root)
        assertNull(proc.stat(42))
        val dir = Files.createDirectory(root.resolve("42"))
        val seen = proc.pids().single()
        Files.delete(dir)
        assertNull(proc.stat(seen))
    }

    @Test
    fun `spaces and parentheses in the command do not shift stat fields`() {
        val file = Files.createDirectories(root.resolve("42")).resolve("stat")
        Files.writeString(file, "42 (worker) (2)) S 7 3 " + "0 ".repeat(16) + "12345 0")
        assertEquals(ProcessStat('S', 7, 3, 12345), LinuxProc(root).stat(42))
    }

    @Test
    fun `malformed stat is not evidence of process exit`() {
        val file = Files.createDirectories(root.resolve("42")).resolve("stat")
        val malformed =
            listOf(
                "42 broken",
                "42 (cmd) Z 1",
                "42 (cmd) R 1 broken",
                "42 (x) R 1 2 " + "0 ".repeat(16) + "x",
                "42 (x) R 1 2 " + "0 ".repeat(16) + "-1",
                "99 (x) R 1 2 " + "0 ".repeat(16) + "123",
            )
        for (bad in malformed) {
            Files.writeString(file, bad)
            assertThrows<IOException> { LinuxProc(root).stat(42) }
        }
    }

    @Test
    fun `an empty stat is not evidence of process exit`() {
        val file = Files.createDirectories(root.resolve("42")).resolve("stat")
        Files.writeString(file, "")

        assertThrows<IOException> { LinuxProc(root).stat(42) }
    }

    @Test
    fun `a stat this user may not read is refused, not read as an exit`() {
        val file = Files.createDirectories(root.resolve("42")).resolve("stat")
        Files.writeString(file, "42 (worker) S 7 3 " + "0 ".repeat(16) + "12345 0")
        assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView::class.java) != null, "POSIX permissions")
        Files.setPosixFilePermissions(file, emptySet())
        assumeFalse(Files.isReadable(file), "this user reads a file whatever its mode says")

        // Reading it as an exit would hide a live process, which every caller of pids() + stat() reads as gone.
        assertThrows<IOException> { LinuxProc(root).stat(42) }
    }

    @Test
    fun `an entry that is not a PID is left out of the listing`() {
        Files.createDirectories(root.resolve("42"))
        Files.createDirectories(root.resolve("self"))
        Files.writeString(root.resolve("uptime"), "1 1")

        assertEquals(listOf(42L), LinuxProc(root).pids())
    }
}
