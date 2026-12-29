// NEW: Oct 10, 2026 — AgedFiles removes what a store holds from before a moment, by last write.
package splice.storage.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions

class AgedFilesTest {

    @TempDir
    lateinit var dir: Path

    private fun file(name: String, bytes: Int, writtenMs: Long): Path {
        val path = dir.resolve(name)
        Files.createDirectories(path.parent)
        Files.write(path, ByteArray(bytes))
        Files.setLastModifiedTime(path, FileTime.fromMillis(writtenMs))
        return path
    }

    @Test
    fun `only files last written before the moment are counted and removed, nested ones included`() {
        val old = file("a/old.jsonl", 10, 1_000)
        val nested = file("a/b/older.jsonl", 5, 500)
        val fresh = file("fresh.jsonl", 7, 5_000)
        val aged = AgedFiles(dir)

        assertEquals(15L, aged.deleteBefore(2_000), "it frees the bytes of what it removed")
        assertTrue(Files.notExists(old) && Files.notExists(nested))
        assertTrue(Files.exists(fresh))
        assertEquals(7L, aged.census().bytes)

        // A file gone by the time it is asked about costs only itself.
        file("a/gone.jsonl", 3, 500)
        file("z.jsonl", 2, 500)
        val vanishing = AgedFiles(dir) { path ->
            if (path.fileName.toString() == "gone.jsonl") Files.delete(path)
            Files.getLastModifiedTime(path).toMillis()
        }
        assertEquals(2L, vanishing.deleteBefore(2_000))
        assertEquals(AgedFiles.Census(1, 7, 5_000), vanishing.census())

        // A store that never wrote is empty; one whose folder cannot be reached is not counted as empty.
        val closed = Files.createDirectories(dir.resolve("closed/store")).parent
        assertEquals(AgedFiles.Census(0, 0, null), AgedFiles(dir.resolve("never")).census())
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(closed), "root reads a folder whatever its mode")
            assertThrows(IOException::class.java) { AgedFiles(closed.resolve("store")).census() }
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `dotfiles and symbolic links are left alone`() {
        val lock = file("store/.lock", 3, 1)
        val target = file("outside/target.bin", 9, 1)
        val inside = lock.parent
        val link = Files.createSymbolicLink(inside.resolve("link"), target)

        assertEquals(0L, AgedFiles(inside).deleteBefore(Long.MAX_VALUE))
        assertTrue(Files.exists(lock) && Files.exists(target) && Files.isSymbolicLink(link))
    }
}
