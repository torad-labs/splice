package splice.usage.sources.observability

import splice.core.perf.observation.PerfIssue

/**
 * What the recorder could not keep, each entry with the time it describes: a read is marked only by the entries its
 * period meets, and an entry goes when the history it describes does.
 *
 * Until Dec 24, 2026 an entry was one lifetime count for each code with no time, and every restart added more. Each
 * read of the files met all of them, so no answer was complete after the first restart.
 */
internal class PerfHistoryIssues {
    private data class Entry(val code: String, val fromMs: Long, val untilMs: Long, val count: Long)
    private val entries = ArrayList<Entry>()

    /** Takes over what an earlier session saved or the recorder reports. An entry saved before entries had times
     *  describes no period, so it is left out. */
    @Synchronized
    fun addAll(reported: List<PerfIssue>) {
        reported.forEach { issue ->
            val from = issue.fromMs
            val until = issue.untilMs
            if (from != null && until != null) add(issue.code, from, until, issue.count)
        }
    }

    /** Entries of one code that touch become one. */
    @Synchronized
    fun add(code: String, fromMs: Long, untilMs: Long, count: Long = 1) {
        val touching = entries.filter { it.code == code && it.fromMs <= untilMs && fromMs <= it.untilMs }
        entries.removeAll(touching)
        entries += touching.fold(Entry(code, fromMs, untilMs, count), ::span)
        val same = entries.filter { it.code == code }.sortedBy(Entry::fromMs)
        if (same.size > MAX_ENTRIES_PER_CODE) {
            val (first, second) = same.zipWithNext().minBy { (a, b) -> b.fromMs - a.untilMs }
            entries.removeAll(listOf(first, second))
            entries += span(first, second)
        }
    }

    /** Drops what describes only history from before [retainedFromMs]. */
    @Synchronized
    fun expire(retainedFromMs: Long) {
        entries.removeAll { it.untilMs <= retainedFromMs }
    }

    @Synchronized
    fun list(): List<PerfIssue> = entries.map {
        PerfIssue(it.code, HISTORY_SINK, it.count, fromMs = it.fromMs, untilMs = it.untilMs)
    }

    private fun span(first: Entry, second: Entry): Entry = first.copy(
        fromMs = minOf(first.fromMs, second.fromMs),
        untilMs = maxOf(first.untilMs, second.untilMs),
        count = first.count + second.count,
    )
}

// Keep eight entries a code, as a read does; past that the two closest together become one, so the least healthy time
// is marked with them.
private const val MAX_ENTRIES_PER_CODE = 8
