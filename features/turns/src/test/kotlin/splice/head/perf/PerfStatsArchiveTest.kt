// NEW: V4-133 — PerfStats' opt-in archive: a rotated-out generation is copied into archiveDir,
// timestamped, before JsonlSink would otherwise discard it; the sweep evicts generations past the
// person's history window and keeps the rest. maxBytes = 1 forces every record() past the first to
// rotate, so the sequence needs only a handful of rows rather than 64 MB of turns.
//
// Oct 10, 2026: the window is the one setting a person sets for their whole history (Settings > Your
// data), so the last case here is the one that was unreachable before — they chose to keep
// everything, and the sweep has nothing it may delete.
package splice.head.perf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.HistoryWindow
import splice.core.perf.KeptHistory
import splice.core.perf.TurnPerf
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

private const val DAY_MS = 24L * 60 * 60 * 1000

class PerfStatsArchiveTest {
    private var now = 0L

    private fun meta() = PerfRowMeta(model = "m", outcome = "ok", compact = false)
    private fun row(stats: PerfStats) = stats.record(meta(), TurnPerf { 0L }.snapshot())

    /** Three rows a day apart, each of the last two rotating the log. The third archives the first generation, the one
     *  file [archiveDir] then holds. The clock stands at the third row. */
    private fun rotatedTwice(tmp: Path, archiveDir: Path, window: HistoryWindow): PerfStats {
        val stats = PerfStats(
            tmp.resolve("perf.jsonl"),
            clock = { now },
            archiveDir = archiveDir,
            kept = KeptHistory { window },
            maxBytes = 1,
        )
        row(stats)
        now += DAY_MS
        row(stats) // rotates, no .1 yet
        now += DAY_MS
        row(stats) // rotates, archives the first generation
        assertTrue(AsyncFileIo.drain())
        return stats
    }

    private fun archivedIn(archiveDir: Path): List<Path> = Files.list(archiveDir).use { it.toList() }

    @Test
    fun `the sweep evicts an archived generation past the window and keeps the rest`(@TempDir tmp: Path) {
        val archiveDir = tmp.resolve("archive")
        val stats = rotatedTwice(tmp, archiveDir, HistoryWindow(5))
        val firstArchived = archivedIn(archiveDir).single()

        // Age that archived file past the 5-day window relative to where the clock is about to go,
        // then trigger one more rotation so sweepArchive runs again and must evict it.
        Files.setLastModifiedTime(firstArchived, FileTime.fromMillis(now - 10 * DAY_MS))
        now += DAY_MS
        row(stats) // rotates, archives the second generation, and sweeps
        assertTrue(AsyncFileIo.drain())

        val remaining = archivedIn(archiveDir)
        assertEquals(1, remaining.size, "the stale generation was evicted; the fresh one was kept")
        assertTrue(Files.notExists(firstArchived), "the specific stale file is gone, not just outnumbered")
        assertNotEquals(firstArchived.fileName, remaining.single().fileName, "the survivor is the NEW generation")
    }

    @Test
    fun `a person who keeps everything keeps every archived generation`(@TempDir tmp: Path) {
        val archiveDir = tmp.resolve("archive")
        val stats = rotatedTwice(tmp, archiveDir, HistoryWindow(null))
        val archived = archivedIn(archiveDir).single()

        // A year on, with the file as old as the install: a window that keeps everything has no
        // horizon to compare it against, so the sweep must leave it where it is.
        Files.setLastModifiedTime(archived, FileTime.fromMillis(now - 365 * DAY_MS))
        now += DAY_MS
        row(stats)
        assertTrue(AsyncFileIo.drain())

        assertTrue(Files.exists(archived), "forever deletes nothing, however old the generation is")
        assertEquals(2, archivedIn(archiveDir).size, "and the new generation lands beside it")
    }
}
