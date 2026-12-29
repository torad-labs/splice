// A daemon that hands over leaves each turn it still finishes as one file, and the next daemon counts those files in
// order. One file whose bytes were not text, or that could not be read, stopped the count there: at every later turn it
// stopped at the same file again, so no turn left after it was ever in its session's cost.
package splice.head.perf

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.util.LogSink
import splice.head.headDeps
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val LEFT_BEHIND = "a6b15bd7-1c2d-4e5f-8a9b-0c1d2e3f4a5b"

class DamagedLeftRowTest {
    @Test
    fun `a left file that cannot be read keeps no later one from being counted`(@TempDir tmp: Path) = runBlocking {
        val left = Files.createDirectory(tmp.resolve("perf-retired"))
        val unreadable = Files.createDirectory(left.resolve("1-1.row.json"))
        val damaged = Files.write(left.resolve("1-2.row.json"), byteArrayOf(0xC3.toByte(), 0x28))
        val whole = left.resolve("1-3.row.json")
        val ts = System.currentTimeMillis() - 1_000
        Files.writeString(
            whole,
            """{"ts":$ts,"model":"m","outcome":"ok","session_id":"$LEFT_BEHIND","in_tokens":7,"out_tokens":1}""",
        )
        val said = CopyOnWriteArrayList<String>()
        val totals = SessionTotals(tmp.resolve("session-totals.json"), TurnPrice(null))
        val books = PerfStats(tmp.resolve("perf.jsonl"), log = LogSink { said += it }, totals = totals)
        val deps = headDeps(tmp)

        withBookedHead(deps.copy(stores = deps.stores.copy(perfStats = books))) { repeat(3) { turn() } }

        assertEquals(1L, totals.totalFor(LEFT_BEHIND)?.models?.values?.sumOf { it.turns }, "counted, and once: $said")
        assertFalse(Files.exists(whole), "a counted turn's file is removed")
        assertFalse(Files.exists(damaged), "a file that holds no row is removed too")
        assertTrue(Files.exists(unreadable), "one that could not be read may be readable at a later turn")
        assertEquals(1, said.count { "1-2.row.json" in it && "not a request row" in it }, "$said")
        assertEquals(1, said.count { "1-1.row.json" in it }, "said once and not at every turn: $said")
        totals.flushNow()
    }
}
