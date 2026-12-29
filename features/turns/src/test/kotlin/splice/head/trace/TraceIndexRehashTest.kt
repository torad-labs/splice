// NEW: a trace pack's index that grows holds two tables while it copies the old one over, and is charged for both.
package splice.head.trace

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.syntheticHeapBudget
import splice.head.trace.body.TraceBodyPack
import splice.head.trace.body.TracePackFormat
import splice.head.trace.body.TracePackIndex
import splice.storage.DayBodyBudget
import java.nio.file.Files
import java.nio.file.Path

// Half of a 65,536-slot table, and a few entries more: a head that reads this pack grows its index past that table.
private const val PACK_ENTRIES = 32_768 + 200

// The 65,536 slots the index leaves and the 131,072 it moves to, at 24 bytes a slot.
private const val BOTH_TABLES_BYTES = (65_536L + 131_072L) * 24L

class TraceIndexRehashTest {
    /** The day's pack as an earlier run of the head left it. */
    private fun packedDay(trace: Path) {
        Files.createDirectories(trace)
        val file = TracePackFormat.V2.pack(trace.resolve("$TRACED_HEAD-$TRACED_DAY.jsonl"))
        val budget = DayBodyBudget(minFreeBytes = 0)
        budget.withLock(trace) {
            TraceBodyPack(file, TracePackIndex(syntheticHeapBudget()), budget = budget).use { pack ->
                repeat(PACK_ENTRIES) {
                    val _ = pack.put("\"entry-$it\"".toByteArray())
                }
            }
        }
    }

    @Test
    fun `a head that indexes a busy day's pack is charged for both tables while the index grows`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        packedDay(tmp.resolve("trace"))
        val heap = syntheticHeapBudget()

        val _ = TracedHead(tmp, status = 400, body = """{"error":{"message":"no"}}""", heap = heap).turn()

        val peak = heap.retentionSnapshot().peakEstimatedChargedBytes
        assertTrue(peak >= BOTH_TABLES_BYTES, "charged $peak bytes at most, with $BOTH_TABLES_BYTES of tables held")
    }
}
