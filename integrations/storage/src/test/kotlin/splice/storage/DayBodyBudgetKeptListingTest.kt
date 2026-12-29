// NEW (Dec 24, 2026): a writer keeps its listing of the trace directory from one record to the next, so a record no
// longer measures every file of every day kept. A kept listing must leave no bytes out, or the directory outgrows its
// caps. Each way it could is met here on its own, for the cap on bodies and the one on index lines: a record is saved,
// which lists the directory; then something is written that the kept listing may not show; and the next record passes
// the cap unless those bytes are counted and the oldest day makes room. Nor may it still count a day that has made
// room, which would be removed over and over. DayBodyBudgetHoldTest holds a kept listing against a whole one over
// random calls.
package splice.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.io.JsonlForce
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant

private val NOW = Instant.parse("2026-10-05T12:00:00Z").toEpochMilli()
private const val TODAY = "2026-10-05"
private const val YESTERDAY = "2026-10-04"
private const val LONG_OVER = "2026-10-01"

// why: a directory whose names last changed an hour ago is listed once; one that changed a second ago may change again
// within the tick of its clock.
private const val AN_HOUR_AGO = 3_600_000L
private const val JUST_NOW = 1_000L

// why: three days' files and a first record come to 1,100 bytes. What is written next and the record after it, 500
// each, pass the cap by 100 unless the day long over goes.
private const val CAP = 2_000L
private const val LONG_OVER_BYTES = 800L
private const val FIRST_BYTES = 100L
private const val ADDED_BYTES = 500L

class DayBodyBudgetKeptListingTest {
    @Test
    fun `what is written after a listing was kept counts against both caps, whoever wrote it and wherever`(
        @TempDir root: Path,
    ) {
        val outgrown = Written.entries.flatMap { written ->
            Since.entries.filter { bytes(root, written, it) > CAP }.map { "$written, $it" }
        }
        assertEquals(emptyList<String>(), outgrown, "the directory outgrew its cap")
    }

    @Test
    fun `a day that made room is removed once, even where the directory's time does not say so`(@TempDir root: Path) {
        for (written in Written.entries) {
            val folder = Folder(Files.createDirectory(root.resolve(written.name)), written, NOW - AN_HOUR_AGO)
            val removals = ArrayList<String>()
            val mine = writer { line ->
                removals += line
                check(removals.size == 1) { "$written: a day was removed again: $removals" }
                folder.changed()
            }
            folder.record(mine, TODAY, FIRST_BYTES)
            repeat(2) { folder.record(mine, TODAY, ADDED_BYTES) }
            assertEquals(1, removals.size, "$written: no day made room")
        }
    }

    /** How much of [written] a directory holds once a record followed what happened [since] the one before it. */
    private fun bytes(root: Path, written: Written, since: Since): Long {
        val age = if (since == Since.ANOTHERS_NEW_FILE_IN_ONE_TICK) JUST_NOW else AN_HOUR_AGO
        val folder = Folder(Files.createDirectory(root.resolve("$written-$since")), written, NOW - age)
        val mine = writer()
        folder.record(mine, TODAY, FIRST_BYTES)
        when (since) {
            Since.OWN_RECORD_OF_A_DAY_LONG_OVER -> folder.record(mine, LONG_OVER, ADDED_BYTES)
            Since.ANOTHERS_RECORD_OF_TODAY -> folder.record(writer(), TODAY, ADDED_BYTES)
            Since.ANOTHERS_RECORD_OF_YESTERDAY -> folder.record(writer(), YESTERDAY, ADDED_BYTES)
            Since.ANOTHERS_RECORD_OF_A_DAY_LONG_OVER -> folder.record(writer(), LONG_OVER, ADDED_BYTES)
            Since.ANOTHERS_NEW_FILE -> folder.record(writer(), TODAY, ADDED_BYTES, head = "kimi")
            Since.ANOTHERS_NEW_FILE_IN_ONE_TICK -> {
                folder.record(writer(), TODAY, ADDED_BYTES, head = "kimi")
                folder.changed()
            }
            Since.OWN_RECORD_IN_ANOTHER_DIRECTORY -> {
                folder.record(mine, TODAY, ADDED_BYTES)
                val earlier = NOW - age - AN_HOUR_AGO
                val twin = Folder(Files.createDirectory(root.resolve("$written-twin")), written, earlier)
                twin.record(mine, TODAY, FIRST_BYTES)
                folder.changed(earlier)
            }
        }
        folder.record(mine, TODAY, ADDED_BYTES)
        return folder.bytes()
    }

    private fun writer(log: LogSink = LogSink { }): DayBodyBudget = DayBodyBudget(
        CAP,
        minFreeBytes = 0L,
        space = DayVolumeSpace { Long.MAX_VALUE / 4 },
        clock = WallClock { NOW },
        force = JsonlForce { _, _ -> },
        indexMaxBytes = CAP,
        log = log,
    )
}

/** What happened between two records of one writer. */
private enum class Since {
    OWN_RECORD_OF_A_DAY_LONG_OVER,
    ANOTHERS_RECORD_OF_TODAY,
    ANOTHERS_RECORD_OF_YESTERDAY,
    ANOTHERS_RECORD_OF_A_DAY_LONG_OVER,
    ANOTHERS_NEW_FILE,
    ANOTHERS_NEW_FILE_IN_ONE_TICK,

    /** In one whose names last changed at the very time this one then shows. */
    OWN_RECORD_IN_ANOTHER_DIRECTORY,
}

/** What a record adds to its day: bodies to the day's pack, or a line to the day file itself. */
private enum class Written(val ending: String) {
    BODIES(DAY_BODY_V2_SUFFIX),
    LINES(""),
}

/** One head's days of [written] in [dir], whose names last changed at [changedAt]. */
private class Folder(private val dir: Path, private val written: Written, private val changedAt: Long) {
    init {
        Files.createFile(dir.resolve("directory.days.lock"))
        Files.write(file("claude", LONG_OVER), ByteArray(LONG_OVER_BYTES.toInt()))
        listOf(YESTERDAY, TODAY).forEach { Files.write(file("claude", it), ByteArray(FIRST_BYTES.toInt())) }
        changed()
    }

    /** Dates the last change of a name in the directory at [at]. */
    fun changed(at: Long = changedAt) {
        Files.setLastModifiedTime(dir, FileTime.fromMillis(at))
    }

    /** [writer] is granted [bytes] for [head]'s [day] and writes them, as a trace record does. */
    fun record(writer: DayBodyBudget, day: String, bytes: Long, head: String = "claude") {
        val file = file(head, day)
        writer.withLock(dir) {
            when (written) {
                Written.BODIES -> writer.admit(file, bytes)
                Written.LINES -> assertNull(writer.admitIndex(file, bytes))
            }
            Files.write(file, ByteArray(bytes.toInt()), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }

    fun bytes(): Long = Files.list(dir).use { files ->
        files.filter { it.fileName.toString().endsWith(".jsonl${written.ending}") }.mapToLong(Files::size).sum()
    }

    private fun file(head: String, day: String): Path = dir.resolve("$head-$day.jsonl${written.ending}")
}
