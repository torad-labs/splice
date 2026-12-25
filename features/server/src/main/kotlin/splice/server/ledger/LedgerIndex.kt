// NEW: server mode (docs/specs/server-mode.md, F5). What a worker holds of a ledger that is never rolled: the rows of
// the last days, which the console and most reports ask for, and for every hour before them only how many rows arrived
// in it and where they lie in the journal, so a server that runs for years reads an old window back from its file.
package splice.server.ledger

import splice.server.state.JournalSpan
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

// why: the console's Server page asks for the last seven days every few seconds, and one day more keeps that window
// here when the newest row is a little ahead of the clock.
private const val HELD_DAYS = 8L

/** Not safe for concurrent use: [UsageLedger] calls it under its own lock. */
internal class LedgerIndex {
    private val recent = ArrayDeque<HeldRow>()
    private val hours = HashMap<Instant, HourRows>()
    private val kept = Duration.ofDays(HELD_DAYS)
    private var newest = Instant.EPOCH

    // Every row that arrived from here on is in [recent].
    private var heldFrom = Instant.MIN

    /** Counts [row], which lies at [span]. */
    fun add(row: LedgerRow, span: JournalSpan) {
        val at = Instant.parse(row.at)
        val hour = hours.getOrPut(at.truncatedTo(ChronoUnit.HOURS)) { HourRows(span) }
        hour.count++
        hour.span = hour.span.copy(end = span.end)
        recent.addLast(HeldRow(at, row))
        newest = maxOf(newest, at)
        val floor = newest.minus(kept)
        while (recent.first().at < floor) {
            recent.removeFirst()
            heldFrom = floor
        }
    }

    /** How many rows arrived in each UTC hour, by the hour's start. */
    fun counts(): Map<Instant, Int> = hours.mapValues { it.value.count }

    /** The rows that arrived in [from, to), in the order written, or null when some are no longer held. */
    fun held(from: Instant, to: Instant): List<LedgerRow>? =
        if (from < heldFrom) null else recent.filter { it.at in from..<to }.map { it.row }

    /** The part of the journal that holds every row that arrived in [from, to), among others; null when none did. */
    fun span(from: Instant, to: Instant): JournalSpan? {
        val asked = hours.filterKeys { it < to && it.plus(1, ChronoUnit.HOURS) > from }.values.map { it.span }
        return if (asked.isEmpty()) null else JournalSpan(asked.minOf { it.start }, asked.maxOf { it.end })
    }

    private data class HeldRow(val at: Instant, val row: LedgerRow)

    /** One hour's rows: how many, and where the first to the last of them lie. */
    private data class HourRows(var span: JournalSpan, var count: Int = 0)
}
