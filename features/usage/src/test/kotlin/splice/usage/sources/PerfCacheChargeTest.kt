// The perf caches evict by the bytes they say they hold, so what they keep and do not charge has no limit.
package splice.usage.sources

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.usage.perf.PerfProjectedKeys
import splice.usage.perf.PerfRowsSource
import java.nio.file.Files
import java.nio.file.Path

private const val ROWS = 20
private const val TEXT_CHARS = 400
private const val FIRST_TS = 1_000L

// Enough unknown names to spend the names a cache of COMPACT_LIMIT may share, so no field set is shared after them.
private const val UNKNOWN_NAMES = 60
private const val COMPACT_LIMIT = 256L * 1_024

// The field sets six counters can make, less the empty one and the whole one.
private const val FIELD_SETS = 62

// Less than one kept field set takes: its list of names, their order and their hashes.
private const val FIELD_SET_BYTES = 100L

class PerfCacheChargeTest {
    private val counters =
        listOf("total", "first_byte", "in_tokens", "out_tokens", "cached_tokens", "cache_write_tokens")

    @Test
    fun `a whole row is charged for each description it keeps`(@TempDir dir: Path) {
        val plain = wholeRowsCharge(dir, "plain", "")
        val descriptions = listOf(
            "provider_message",
            "door",
            "held_on",
            "capability_skipped",
            "capability_failed",
            "worked_for",
            "agent_id",
            "parent_agent_id",
        )
        for (field in descriptions) {
            val charged = wholeRowsCharge(dir, field, ""","$field":"${"x".repeat(TEXT_CHARS)}"""") - plain
            assertTrue(charged >= ROWS * TEXT_CHARS * PERF_CHAR_BYTES, "$field adds $charged bytes to $ROWS rows")
        }
    }

    @Test
    fun `a compact cache is charged for each field set it keeps`(@TempDir dir: Path) {
        val steady = compactCharge(dir.resolve("steady")) { counters }
        val varied = compactCharge(dir.resolve("varied")) { row ->
            counters.filterIndexed { bit, _ -> row and (1 shl bit) != 0 }
        }
        val charged = varied - steady
        assertTrue(charged >= FIELD_SETS * FIELD_SET_BYTES, "$FIELD_SETS more field sets add $charged bytes")
    }

    /** What the whole-row tier says it holds once the turns route has read [ROWS] rows that end in [described]. */
    private fun wholeRowsCharge(dir: Path, name: String, described: String): Long {
        val file = Files.createDirectory(dir.resolve(name)).resolve("head-perf.jsonl")
        Files.write(file, List(ROWS) { """{"ts":${FIRST_TS + it},"outcome":"ok","model":"synthetic"$described}""" })
        val cache = PerfRowsCache()
        val source = PerfRowsFileSource(file, cache = cache)
        read(PerfTurnsRoute(syntheticHead(PerfRowsSource { source.window(it) })), ROWS)
        return cache.retainedBytes
    }

    /** What the compact tier says it holds once a repeat read has answered from it: a first row that spends the shared
     *  names, then one row for each field set, with the counters [of] names. */
    private fun compactCharge(dir: Path, of: (Int) -> List<String>): Long {
        val file = Files.createDirectory(dir).resolve("head-perf.jsonl")
        val unknown = (0 until UNKNOWN_NAMES).map { "noise_$it" }
        val rows = (0..FIELD_SETS).map { row ->
            val fields = if (row == 0) unknown + counters else of(row)
            """{"ts":${FIRST_TS + row}${fields.joinToString("") { ""","$it":7""" }},"outcome":"ok"}"""
        }
        Files.write(file, rows)
        val cache = PerfRowsCache(
            limitBytes = COMPACT_LIMIT,
            keep = PerfCompactRetention(),
            limitRows = Int.MAX_VALUE,
            numeric = PerfProjectedKeys.numeric,
            dense = true,
        )
        val route = PerfTurnsRoute(syntheticHead(PerfRowsFileSource(file, compact = cache)))
        repeat(2) { read(route, rows.size) }
        return cache.retainedBytes
    }

    private fun read(route: PerfTurnsRoute, rows: Int) {
        assertEquals(rows.toLong(), route.turns(FIRST_TS).getValue("count").jsonPrimitive.long)
    }
}
