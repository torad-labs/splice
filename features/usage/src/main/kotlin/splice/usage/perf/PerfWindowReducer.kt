// Per-head window filtering, ordering, pricing, and usage folding for GET /api/perf/turns, split out of PerfRoutes.
package splice.usage.perf

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.model.TurnPrice
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup

/** Reduces one head's [PerfRowsSource] window against an [AskedWindow] and encodes its JSON payload. */
internal class PerfWindowReducer(
    private val heads: UsageHeadLookup,
    private val encoder: PerfRowEncoder = PerfRowEncoder(),
) {
    fun reduce(
        head: UsageHead,
        source: PerfRowsSource,
        asked: AskedWindow,
        names: HeadAccountNames,
    ): JsonObject {
        if (source is ProjectedPerfRowsSource) {
            val gaps = decisions(head)
            return source.projected(asked.since) { projection -> turnsJson(head, projection, asked, names, gaps) }
        }
        val read = source.window(asked.since)
        return turnsJson(
            head,
            object : PerfRowsProjection {
                override val window: PerfRowsWindow = read
                override fun complete(rows: List<PerfRow>): List<PerfRow> = rows
            },
            asked,
            names,
            decisions(head),
        )
    }

    /** One classification for a read's counters and for each row's own figure (TurnPriceGap), priced on one catalog
     *  snapshot: live() asks splice.toml's stamp, and asking it per row was a file stat per priced row
     *  (measured with jstack). */
    private fun decisions(head: UsageHead): TurnPriceGap =
        TurnPriceGap(head.statusline.catalog?.live()?.let(::TurnPrice), AccountPlans(head, heads.billing(head.key)))

    private fun turnsJson(
        head: UsageHead,
        projection: PerfRowsProjection,
        asked: AskedWindow,
        names: HeadAccountNames,
        /** The read's pricing decisions, shared with every further question of it, so an ask prices no row twice. */
        gaps: TurnPriceGap,
    ): JsonObject {
        val read = projection.window
        // an account filter asks by ref, and a row reads its ref and label, whatever value the row was written with
        val filter = asked.filter.reading(names)
        val reading = AccountReading(names)
        // The filters narrow the WINDOW, then the clamp takes the newest of what matched: a filter run
        // after the clamp finds nothing older than the slice (V4-444).
        val matching = read.rows.filter(filter::matches)
        val rows = projection.complete(kept(matching, asked.rows, gaps))
        return buildJsonObject {
            put("key", head.key)
            put("order", asked.rows.order.wire)
            put("count", matching.size)
            put("truncated", matching.size > rows.size)
            read.readError?.let { put("read_error", it) }
            // `usage=0` leaves the block out: it is a fold over every matching row, and a caller that reads only
            // `count` and `rows` (Settings asks about a hundred such counts) must not pay for figures it drops.
            val usage = asked.figures.usageJson(matching, gaps, asked.zone, reading)
            if (usage != null) put("usage", usage)
            // Over every row of the window the filters matched, never the newest n: a busy command's day is more than n rows.
            if (asked.figures.peak) put("at_once", PerfPeak(matching).json())
            putJsonArray("rows") { rows.forEach { add(encoder.encode(it, gaps, asked.tags, reading)) } }
            longestSilence(filter, matching)?.let { (row, silence) ->
                put("longest_silence_ms", silence)
                put("longest", encoder.encode(projection.complete(listOf(row)).single(), gaps, asked.tags, reading))
            }
            // Each further question the request carried reads the window already in hand: the cost of a read is the
            // file's, not the question's, so ten questions are one read (Settings asks about a hundred counts).
            if (asked.asks.isNotEmpty()) {
                putJsonArray("asks") { asked.asks.forEach { add(turnsJson(head, projection, it, names, gaps)) } }
            }
        }
    }

    /** The [rows] of [matching] the clamp keeps, oldest first for the newest and dearest first for the price. */
    private fun kept(matching: List<PerfRow>, rows: AskedRows, gaps: TurnPriceGap): List<PerfRow> = when (rows.order) {
        TurnsOrder.NEWEST -> matching.sortedBy { it.ts }.takeLast(rows.n)
        // Dearest first over the whole window; a request with no figure sorts after every priced one.
        TurnsOrder.PRICE -> matching.map { it to (gaps.value(it) ?: Double.NEGATIVE_INFINITY) }
            .sortedWith(compareByDescending<Pair<PerfRow, Double>> { it.second }.thenByDescending { it.first.ts })
            .take(rows.n)
            .map { it.first }
    }

    /** For `test=waited`: the matching request that sat through the longest silence, over every matching row. */
    private fun longestSilence(filter: TurnsFilter, matching: List<PerfRow>): Pair<PerfRow, Long>? {
        val floor = filter.waits.silenceMs
        return if (filter.waits.test != TurnsTest.WAITED_OUT || floor == null) {
            null
        } else {
            matching.map { it to TurnsTest.WAITED_OUT.silence(it, floor) }.maxByOrNull { it.second }
        }
    }
}
