package splice.observability.aggregate

import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfObservationLimits
import java.util.TreeMap
import java.util.function.LongSupplier

/**
 * What the recorder could not record, counted by the minute it happened to, so that it marks no other.
 *
 * Until Dec 24, 2026 these were counts for the whole process with no time. One refused value marked every live answer
 * until the restart, and every page written after it for as long as history keeps the page.
 */
internal class PerfMinuteIssues {
    private val codes = LinkedHashMap<String, TreeMap<Long, Long>>()

    fun mark(code: String, at: Long, count: Long = 1) {
        val minutes = codes.getOrPut(code) { TreeMap() }
        val minute = at - Math.floorMod(at, PerfObservationLimits.AGGREGATE_MINUTE_MS)
        minutes[minute] = (minutes[minute] ?: 0L) + count
        // As many minutes a code as the recorder retains, the newest ones.
        if (minutes.size > PerfObservationLimits.RETAINED_MINUTES) minutes.pollFirstEntry()
    }

    fun addAll(other: PerfMinuteIssues) {
        other.codes.forEach { (code, minutes) -> minutes.forEach { (minute, count) -> mark(code, minute, count) } }
    }

    /** One issue for each unbroken run of minutes a code happened in. */
    fun list(): List<PerfIssue> = codes.flatMap { (code, minutes) -> runs(minutes).map { it.issue(code) } }

    private fun runs(minutes: Map<Long, Long>): List<PerfClockSpan> {
        val runs = ArrayList<PerfClockSpan>()
        minutes.forEach { (minute, count) ->
            val until = minute + PerfObservationLimits.AGGREGATE_MINUTE_MS
            val open = runs.lastOrNull()
            if (open != null && open.untilMs == minute) {
                runs[runs.lastIndex] = open.copy(untilMs = until, count = open.count + count)
            } else {
                runs += PerfClockSpan(minute, until, count)
            }
        }
        return runs
    }
}

/** A lifetime [count] kept elsewhere. What it grew by is marked at the minute it grew in. */
internal class PerfLifetimeCount(private val code: String, private val count: LongSupplier) {
    private var placed = 0L

    fun place(at: Long, issues: PerfMinuteIssues) {
        val current = count.asLong
        if (current > placed) {
            issues.mark(code, at, current - placed)
            placed = current
        }
    }
}
