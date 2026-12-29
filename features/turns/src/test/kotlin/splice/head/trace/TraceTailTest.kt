// the trace read from the newest line back: which turns are the newest, when a turn is whole,
// and that a read which holds its turns stops. The files are written by the daemon's own TraceStore.
package splice.head.trace

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val HEAD = "openrouter"
private const val DAY_ONE = 1_789_725_600_000L // 2026-09-18T10:00Z
private const val DAY_MS = 86_400_000L

// DR-186's backstop (JsonlSinkTest's idiom): a read that never reaches its end wedges the suite rather
// than failing, so each case is failed by name past this.
private const val HANG_BACKSTOP_S = 60L

@Timeout(value = HANG_BACKSTOP_S, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TraceTailTest {

    private val rows = TraceRows(heap = splice.head.syntheticHeapBudget())

    private fun List<TracedTurn>.ids() = map(TracedTurn::id)

    @Test
    fun `the newest turns are the ones written to last, and each comes whole`(@TempDir dir: Path) {
        val store = TraceTurnWriter(dir)
        // a starts first and ends last: b's attempt and ending lie between a's attempt and a's ending.
        val a = store.turn("a")
        val b = store.turn("b")
        a.send()
        b.send()
        b.end()
        a.end()
        store.drained()

        val both = rows.turns(dir, HEAD, TraceAsk(last = 2))
        assertEquals(listOf("b", "a"), both.ids(), "oldest first, by each turn's latest record")
        both.forEach { turn ->
            assertEquals(1, turn.attempts.size, turn.id)
            assertNotNull(turn.turn, turn.id)
        }
        val newest = rows.turns(dir, HEAD, TraceAsk(last = 1)).single()
        assertEquals("a", newest.id)
        assertEquals(1, newest.attempts.size, "a's attempt, behind b's records, was not read")
        assertEquals(2, rows.read(dir, HEAD, TraceAsk(last = 1)).onDisk)
    }

    @Test
    fun `a first attempt written after its turn record joins its turn`(@TempDir dir: Path) {
        val store = TraceTurnWriter(dir)
        store.done("older")
        val late = store.turn("late")
        late.end()
        late.send()
        store.drained()

        val turn = rows.turns(dir, HEAD, TraceAsk(last = 1)).single()

        assertEquals("late", turn.id)
        assertEquals(1, turn.attempts.size)
        assertNotNull(turn.turn, "the turn record, written before its first attempt, was left behind")
    }

    @Test
    fun `a read that holds its turns never opens an older day, and the count reads every one`(@TempDir dir: Path) {
        val store = TraceTurnWriter(dir)
        store.done("day-one")
        store.now = DAY_ONE + DAY_MS
        store.done("day-two-a")
        store.done("day-two-b")
        store.drained()
        val dayOne = dir.resolve("$HEAD-2026-09-18.jsonl")

        Files.setPosixFilePermissions(dayOne, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(dayOne), "root reads whatever the mode")
            assertEquals(listOf("day-two-a", "day-two-b"), rows.turns(dir, HEAD, TraceAsk(last = 2)).ids())
            assertEquals(listOf("day-two-a"), rows.turns(dir, HEAD, TraceAsk(last = 20, turn = "day-two-a")).ids())
            assertThrows(IOException::class.java) { rows.read(dir, HEAD, TraceAsk(last = 2)) }
        } finally {
            Files.setPosixFilePermissions(dayOne, PosixFilePermissions.fromString("rw-------"))
        }
    }

    @Test
    fun `a turn whose first attempt is lost is served from what is on disk`(@TempDir dir: Path) {
        val store = TraceTurnWriter(dir)
        store.done("before")
        store.done("cut", sends = 2)
        store.drained()
        val day = dir.resolve("$HEAD-2026-09-18.jsonl")
        val lines = Files.readAllLines(day)
        Files.write(day, lines.filterNot { "\"turn\":\"cut\"" in it && "\"attempt\":1," in it })

        val turn = rows.turns(dir, HEAD, TraceAsk(last = 1)).single()

        assertEquals("cut", turn.id)
        assertEquals(listOf("2"), turn.attempts.map { it.getValue("attempt").toString() })
        assertNotNull(turn.turn)
        assertNull(rows.turns(dir, HEAD, TraceAsk(last = 1, turn = "gone")).firstOrNull())
    }
}
