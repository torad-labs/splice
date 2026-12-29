// NEW: v0.4.0 release (the V4-130 followup) — a day file JsonlSink rotated at DAY_MAX_BYTES keeps its
// older half in `<day>.jsonl.1`, and the read skipped it: that day's view silently started halfway.
// The rolled generations are read first, oldest first (`.2` up, then `.1`), so the day comes back whole and in
// order; a second roll in one day no longer replaces the first (Oct 12).
package splice.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.WallClock
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val DAY_ONE = 1_789_725_600_000L // 2026-09-18T10:00Z

class ActivityDaysRolledTest {

    @Test
    fun `a day rotated twice reads its oldest generation, then the newest, then the live file`(@TempDir dir: Path) {
        val days = ActivityDays(dir, "kimi", retentionDays = 7, clock = WallClock { DAY_ONE })
        Files.writeString(dir.resolve("kimi-2026-09-18.jsonl.2"), "{\"n\":1}\n")
        Files.writeString(dir.resolve("kimi-2026-09-18.jsonl.1"), "{\"n\":2}\n")
        Files.writeString(dir.resolve("kimi-2026-09-18.jsonl"), "{\"n\":3}\n")

        assertEquals(listOf("{\"n\":1}", "{\"n\":2}", "{\"n\":3}"), days.lines().toList())

        // A cut that emptied `.2` leaves a gap: what rolled after it is still the day's, and the next roll goes past it.
        Files.move(dir.resolve("kimi-2026-09-18.jsonl.2"), dir.resolve("kimi-2026-09-18.jsonl.10"))
        Files.writeString(dir.resolve("kimi-2026-09-18.jsonl.3"), "{\"n\":0}\n")
        assertEquals((0..3).map { "{\"n\":$it}" }, days.lines().toList())
        DayGenerations.keep.beforeReplace(dir.resolve("kimi-2026-09-18.jsonl.1"))
        assertEquals("{\"n\":2}\n", Files.readString(dir.resolve("kimi-2026-09-18.jsonl.11")))
        assertTrue(DayFiles(dir, "kimi").purge() is DayPurge.Listed)
        assertEquals(emptyList<Path>(), DirectoryEntries.of(dir).filter { ".jsonl" in it.fileName.toString() })
    }

    @Test
    fun `a character a disk-full append cut short costs its own line, never the day - V4-286`(@TempDir dir: Path) {
        val days = ActivityDays(dir, "kimi", retentionDays = 7, clock = WallClock { DAY_ONE })
        // The first two of the euro sign's three bytes, as JsonlSink's header records an ENOSPC append leaving.
        val cut = byteArrayOf(0xE2.toByte(), 0x82.toByte())
        val bytes = "{\"n\":1}\n{\"price\":\"".toByteArray() + cut + "\n{\"n\":2}\n".toByteArray()
        Files.write(dir.resolve("kimi-2026-09-18.jsonl"), bytes)

        val lines = days.lines().toList()

        assertEquals(3, lines.size, "one line per row, the cut one left for its reader to skip: $lines")
        assertEquals(listOf("{\"n\":1}", "{\"n\":2}"), listOf(lines.first(), lines.last()), "the whole day: $lines")
    }

    @Test
    fun `a day that is there and cannot be read throws why, never reads as an empty day - V4-286`(@TempDir dir: Path) {
        val days = ActivityDays(dir, "kimi", retentionDays = 7, clock = WallClock { DAY_ONE })
        val day = dir.resolve("kimi-2026-09-18.jsonl")
        Files.writeString(day, "{\"n\":1}\n")
        Files.setPosixFilePermissions(day, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(day), "root reads a file whatever its mode")
            val thrown = assertThrows(IOException::class.java) { val _ = days.lines().toList() }
            assertTrue(thrown is AccessDeniedException, "$thrown")
        } finally {
            Files.setPosixFilePermissions(day, PosixFilePermissions.fromString("rw-------"))
        }
    }
}
