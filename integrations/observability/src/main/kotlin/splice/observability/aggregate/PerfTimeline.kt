package splice.observability.aggregate

import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfObservationLimits
import splice.core.perf.observation.PerfStamp

/** The issue code of a span the wall clock skipped. Its bounds are the time nothing was observed. */
public const val PERF_CLOCK_GAP: String = "clock_gap"

/** A half-open span of the timeline, and how many observations it was seen in. */
internal data class PerfClockSpan(val fromMs: Long, val untilMs: Long, val count: Long = 1) {
    fun issue(code: String): PerfIssue = PerfIssue(code, ACCUMULATOR, count, fromMs = fromMs, untilMs = untilMs)
}

/**
 * Epoch anchor plus monotonic deltas prevent wall-clock corrections from shifting an interval or making it negative.
 *
 * The monotonic clock stands still while the computer sleeps, so after a sleep the anchor files everything too early
 * by the time slept. [resume] sees the wall clock ahead, moves the anchor to it and keeps the skipped time as a gap.
 */
internal class PerfTimeline {
    private var origin: PerfStamp? = null

    // The timeline's own time at [origin]: its wall time, never before the epoch.
    private var anchor = 0L
    private var skipped = 0L
    private val skips = ArrayList<PerfClockSpan>()
    private val disagreed = ArrayList<PerfClockSpan>()
    var first = 0L
        private set
    var last = 0L
        private set

    /** The spans a sleep skipped, within the retained minutes. */
    val gaps: List<PerfClockSpan> get() = skips

    /** Where the wall clock disagreed with the timeline and was not followed, within the retained minutes. */
    val disagreements: List<PerfClockSpan> get() = disagreed
    val observed: Long get() = (last - first - skipped).coerceAtLeast(0)

    /** Moves the anchor to [stamp] when its wall clock is ahead of the timeline, and answers the gap that leaves. */
    fun resume(stamp: PerfStamp): PerfClockSpan? {
        val start = origin ?: return null
        val from = maxOf(last, timeOf(stamp, start))
        if (stamp.wallMs - from <= CLOCK_TOLERANCE_MS) return null
        val gap = PerfClockSpan(from, stamp.wallMs)
        origin = stamp
        anchor = stamp.wallMs
        skipped += gap.untilMs - gap.fromMs
        keep(skips, gap)
        return gap
    }

    fun advance(stamp: PerfStamp): Long {
        val start = origin
        if (start == null) {
            origin = stamp
            anchor = stamp.wallMs.coerceAtLeast(0)
            first = anchor
            last = first
        } else {
            val at = timeOf(stamp, start)
            // A stamp taken before the anchor moved agrees with the anchor of its own time.
            val current = stamp.monotonicMs >= start.monotonicMs
            if (current && kotlin.math.abs(at - stamp.wallMs) > CLOCK_TOLERANCE_MS) disagree(at)
            last = maxOf(last, at)
        }
        return last
    }

    /** Where an observation stamped earlier belongs. One from before a gap keeps the wall time it was stamped with. */
    fun attributed(stamp: PerfStamp): Long {
        val start = origin ?: return advance(stamp)
        return if (stamp.monotonicMs < start.monotonicMs) {
            stamp.wallMs.coerceIn(first, last)
        } else {
            timeOf(stamp, start)
        }
    }

    /** How much of the time between [fromMs] and [untilMs] a gap skipped. */
    fun skippedWithin(fromMs: Long, untilMs: Long): Long = skips.sumOf {
        (minOf(it.untilMs, untilMs) - maxOf(it.fromMs, fromMs)).coerceAtLeast(0)
    }

    private fun timeOf(stamp: PerfStamp, start: PerfStamp): Long =
        anchor + (stamp.monotonicMs - start.monotonicMs).coerceAtLeast(0)

    /** Disagreements less than a minute apart are one span, so a clock that stays wrong is one entry. */
    private fun disagree(at: Long) {
        val open = disagreed.lastOrNull()?.takeIf { at < it.untilMs + PerfObservationLimits.AGGREGATE_MINUTE_MS }
        if (open == null) {
            keep(disagreed, PerfClockSpan(at, at + 1))
        } else {
            disagreed[disagreed.lastIndex] =
                PerfClockSpan(minOf(open.fromMs, at), maxOf(open.untilMs, at + 1), open.count + 1)
        }
    }

    /** Adds [span] and drops those that ended before any minute the recorder still holds. */
    private fun keep(spans: MutableList<PerfClockSpan>, span: PerfClockSpan) {
        val retained = span.untilMs - PerfObservationLimits.RETAINED_MINUTES * PerfObservationLimits.AGGREGATE_MINUTE_MS
        spans.removeIf { it.untilMs < retained }
        spans += span
    }
}

// why: Report wall/monotonic disagreement beyond one second while keeping interval attribution monotonic.
private const val CLOCK_TOLERANCE_MS = 1000L
