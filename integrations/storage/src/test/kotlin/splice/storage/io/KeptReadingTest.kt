// NEW: Dec 22, 2026 — a kept reading answers for the file as it is now: the same reading while the file stands, a new
// one after any change, and never an old one for a file that is gone or can no longer be used.
package splice.storage.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

class KeptReadingTest {
    @Test
    fun `a change is read even when the size and modification time stay the same`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("config"), "one")
        val written = Files.getLastModifiedTime(file)
        val kept = KeptReading(file) { Files.readString(it) }
        assertEquals("one", kept.current())
        assertSame(kept.current(), kept.current(), "an unchanged file is not read again")

        val replacement = Files.writeString(dir.resolve("replacement"), "two")
        Files.setLastModifiedTime(replacement, written)
        Files.move(replacement, file, REPLACE_EXISTING)
        assertEquals("two", kept.current())

        // The filesystem's change time moves in ticks, so edit in place until it has moved.
        val changed = FileStat(file, "size").changed
        assumeTrue(changed != null, "a filesystem that keeps change times")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            check(System.nanoTime() < until) { "the filesystem's change time stands still at $changed" }
            Files.writeString(file, "six")
            Files.setLastModifiedTime(file, written)
        } while (FileStat(file, "size").changed == changed)
        assertEquals("six", kept.current())
    }

    @Test
    fun `a file that is gone or no longer usable never answers with its last reading`(@TempDir dir: Path) {
        val file = dir.resolve("config")
        val kept = KeptReading(file) { Files.readString(it).toInt() }
        assertThrows(NoSuchFileException::class.java) { kept.current() }
        Files.writeString(file, "12")
        assertEquals(12, kept.current())
        Files.writeString(file, "broken")
        repeat(2) { assertThrows(NumberFormatException::class.java) { kept.current() } }
        Files.writeString(file, "345")
        assertEquals(345, kept.current())
        Files.delete(file)
        assertThrows(NoSuchFileException::class.java) { kept.current() }
    }
}
