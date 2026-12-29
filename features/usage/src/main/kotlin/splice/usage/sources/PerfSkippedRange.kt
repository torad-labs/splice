// NEW: bounded raw anchors for a canonical pre-window byte range, never a substitute row timestamp.
package splice.usage.sources

import splice.core.perf.PerfKeys

// why: four raw candidates preserve the source reader's existing newest-row and counter evidence depth.
private const val RANGE_ANCHORS = 4

// why: 1 KiB conservatively covers the range object, candidate nodes and bounded list/queue capacities.
private const val RANGE_OVERHEAD_BYTES = 1_024L

/** A skipped range can replay its counter and newest-row candidates only under the same time proof. */
internal class PerfSkippedRange(
    val start: Long,
    var end: Long,
    hint: Long,
) {
    var minimum: Long = hint
        private set
    var maximum: Long = hint
        private set
    private val latest = ArrayList<Candidate>()
    private val counters = ArrayDeque<Candidate>()
    var decoded: Boolean = false
        private set

    val retainedBytes: Long
        get() = RANGE_OVERHEAD_BYTES + latest.sumOf { it.retainedBytes } + counters.sumOf { it.retainedBytes }

    fun add(raw: String, hint: Long, nextEnd: Long) {
        decoded = false
        add(Candidate(hint, nextEnd, raw = raw), raw.contains("\"${PerfKeys.ASYNC_IO_DROPS}\""))
    }

    /** Evicted validated rows retain only bounded evidence; their timestamps need no second parse. */
    fun add(line: PerfCachedLine, nextEnd: Long) {
        if (latest.isEmpty()) decoded = true
        add(Candidate(requireNotNull(line.row).ts, nextEnd, line = line), line.drops.candidate)
    }

    /** Extends the range to [candidate], keeping the newest of its anchors and, when it [counts] drops, of its counters. */
    private fun add(candidate: Candidate, counts: Boolean) {
        minimum = minOf(minimum, candidate.hint)
        maximum = maxOf(maximum, candidate.hint)
        end = candidate.end
        val at = latest.indexOfFirst { it.hint > candidate.hint }.takeIf { it >= 0 } ?: latest.size
        latest.add(at, candidate)
        if (latest.size > RANGE_ANCHORS) latest.removeAt(0)
        if (counts) {
            if (counters.size == RANGE_ANCHORS) counters.removeFirst()
            counters.addLast(candidate)
        }
    }

    fun canSkip(visit: PerfLineVisit): Boolean {
        if (decoded) visit.knownSpan(minimum, maximum)
        return visit.canSkip(minimum, maximum)
    }

    fun replay(visit: PerfLineVisit) {
        (latest + counters).distinctBy { it.end }.sortedBy { it.end }.forEach {
            if (it.line != null) visit.kept(it.line) else visit.raw(requireNotNull(it.raw))
        }
    }

    private data class Candidate(
        val hint: Long,
        val end: Long,
        val raw: String? = null,
        val line: PerfCachedLine? = null,
    ) {
        val retainedBytes: Long
            get() = line?.retainedBytes ?: raw?.let { PERF_STRING_OVERHEAD_BYTES + it.length * PERF_CHAR_BYTES } ?: 0L
    }
}
