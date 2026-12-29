// An hour whose turns had no rate card when they ran reads at the card splice holds now, so installing a
// version that ships list prices prices the history it still holds, not only the turns that come after.
package splice.usage.sources

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.util.WallClock
import splice.head.usage.EconomicsStore
import splice.head.usage.TurnEconomics
import splice.usage.economics.EconomicsRead
import java.nio.file.Files
import java.nio.file.Path

private const val REPRICE_HOUR = 3_600_000L

/** The activity side query, answered by the head with no model: a perf row marked as a local step, and no
 *  economics turn at all — LocalAnswerRows.localAnswer writes the row and never calls the rollup. */
private const val ACTIVITY_ROW =
    """{"ts":3600200,"model":"synthetic","outcome":"ok","local_step":1,"activity_query":1,"req_bytes":1178082}"""

class EconomicsRepriceTest {
    @Test
    fun `an hour recorded with no card reads at the card splice holds now`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        Files.writeString(file, MODELED_WORK_ROW + "\n")
        val uncarded = store(dir, TurnPrice(null))
        uncarded.record(work())
        uncarded.flushNow()
        val recorded = Files.readString(dir.resolve("economics.json"))
        val asRecorded = EconomicsStoreSource(uncarded, PerfRowsFileSource(file)).rows().single()
        assertEquals(1L, asRecorded.cost.unpricedTurns, "with no card the turn was recorded unpriced")

        val carded = store(dir.resolve("carded"), probePrice)
        carded.record(work())
        val expected = EconomicsStoreSource(carded).rows().single()
        val repriced = EconomicsStoreSource(uncarded, PerfRowsFileSource(file), probePrice).rows().single()

        assertEquals(expected.cost, repriced.cost, "the hour reads as if the card had been there all along")
        assertEquals(0L, repriced.cost.unpricedTurns)
        assertNotEquals(0.0, repriced.cost.costUsd)
        assertEquals(
            recorded,
            Files.readString(dir.resolve("economics.json")),
            "the reading never rewrites what the hour recorded",
        )
    }

    // Live, Oct 10: claudex's 03:00 CT hour held 256 side queries beside its 577 turns and read $0.00 with
    // every turn unpriced, because the hour rebuilt from the rows carried 714 local steps where the rollup
    // recorded 458. A row the rollup never counted cannot be what makes an hour a different hour.
    // Until Oct 23, 2026 a torn line with no time refused the whole reprice, so claudex's unpriced hours read unpriced
    // though its log held their turns. An hour that line's row can lie in is left as it was recorded: with the row gone
    // there is nothing to price it by. It is still read, since Nov 10, 2026, when a build that refuses the probe
    // counted it, because the line is then no probe in its count (ProbeEconomics.mayCountLostProbe).
    @Test
    fun `an unpriced hour beside a torn line with no time reads at the card splice holds now`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        val lines = listOf(3, 5).map { MODELED_WORK_ROW.replace("3600123", "${it * REPRICE_HOUR + 123}") }
        Files.writeString(
            file,
            listOf(MODELED_WORK_ROW, lines[0], "\u0000".repeat(944), lines[1]).joinToString("\n", postfix = "\n"),
        )
        var now = REPRICE_HOUR + 123
        val uncarded = EconomicsStore(dir.resolve("economics.json"), TurnPrice(null), WallClock { now }, log = { })
        uncarded.record(work())
        now = 4 * REPRICE_HOUR + 123
        uncarded.record(work())
        val carded = store(dir.resolve("carded"), probePrice)
        carded.record(work())
        val expected = EconomicsStoreSource(carded).rows().single()

        val read = assertInstanceOf(
            EconomicsRead.Rows::class.java,
            EconomicsStoreSource(uncarded, PerfRowsFileSource(file), probePrice).read(),
        )

        assertEquals(listOf(REPRICE_HOUR, 4 * REPRICE_HOUR), read.rows.map { it.hour }, "both hours are shown")
        assertEquals(expected.cost, read.rows.first().cost, "the hour away from the torn line, at the card held now")
        assertEquals(1L, read.rows.last().cost.unpricedTurns, "the hour the line's row may be in, as it was recorded")
        assertEquals(emptyList<Long>(), read.notRead, "a build that refuses the probe counted both")
    }

    @Test
    fun `an hour that answered an activity side query is still the turns it counted`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        Files.writeString(file, MODELED_WORK_ROW + "\n" + ACTIVITY_ROW + "\n")
        val uncarded = store(dir, TurnPrice(null))
        uncarded.record(work())
        val repriced = EconomicsStoreSource(uncarded, PerfRowsFileSource(file), probePrice).rows().single()
        assertEquals(0L, repriced.cost.unpricedTurns, "the side query is no turn of the rollup's to match")
        // Fresh input 2 at $3, cached 2 at $0.30, written 1 at $6 and output 10 at $15, each per million tokens.
        assertEquals(1.626e-4, requireNotNull(repriced.cost.costUsd), 1e-12)
    }

    @Test
    fun `an hour whose rows are not the turns it counted keeps the figure it recorded`(@TempDir dir: Path) {
        val file = dir.resolve("head-perf.jsonl")
        // The hour's own row rotated away and a later turn's row stands in its place: not the same turns.
        Files.writeString(file, MODELED_WORK_ROW.replace(""""in_tokens":5""", """"in_tokens":9""") + "\n")
        val uncarded = store(dir, TurnPrice(null))
        uncarded.record(work())
        val repriced = EconomicsStoreSource(uncarded, PerfRowsFileSource(file), probePrice).rows().single()
        assertEquals(1L, repriced.cost.unpricedTurns, "the turn it could not re-derive is still uncounted")
        assertEquals(0.0, repriced.cost.costUsd)
    }

    @Test
    fun `an hour written before the cost field existed stays unknown rather than reading as priced`(
        @TempDir dir: Path,
    ) {
        val file = dir.resolve("head-perf.jsonl")
        Files.writeString(file, MODELED_WORK_ROW + "\n")
        Files.writeString(
            dir.resolve("economics.json"),
            """[{"hour":3600000,"turns":1,"req_bytes":100,"upstream_req_bytes":50,"tools_eager":3,""" +
                """"tools_deferred":2,"deferral_turns":1,"in_tokens":5,"cached_tokens":2,""" +
                """"cache_write_tokens":1,"out_tokens":10}]""",
        )
        val row = EconomicsStoreSource(store(dir, TurnPrice(null)), PerfRowsFileSource(file), probePrice)
            .rows().single()
        assertNull(row.cost.costUsd, "no unpriced count to re-derive from: the hour's cost stays unknown")
    }

    private fun store(dir: Path, price: TurnPrice) =
        EconomicsStore(dir.resolve("economics.json"), price, WallClock { REPRICE_HOUR + 123 }, log = { })

    /** The turn [MODELED_WORK_ROW] is the perf row of. */
    private fun work(): TurnEconomics = turn("synthetic", 5, 100, 50, 3L to 2L)
}
