package splice.usage.perf.query

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfHistory
import splice.observability.aggregate.PERF_CLOCK_GAP
import splice.observability.aggregate.PERF_RETENTION_EXPIRED
import splice.storage.io.PerfWorkBudget

/**
 * The recorder's aggregates for a query: its files for the minutes it has written and let go of, and its live
 * minutes for the rest.
 *
 * The live recorder's copy of a minute is the newer one, so the files answer only for the minutes before the ones it
 * still holds. Until Nov 11, 2026 both were read for the whole period and a live minute replaced its file by its
 * start time. A read that coarsens the files (any longer than a few minutes) no longer has that start time, so both
 * copies counted: for ten minutes that day the files held 92 completions, the live recorder 31 of the same,
 * and the summary answered 123.
 *
 * One minute is both's: the first one the live recorder holds, when the daemon started partway through it. Its file
 * holds what an earlier boot observed in it, under that boot's own identity, and those are read from the file.
 */
internal class PerfAggregateQuery(private val sources: PerfQuerySources) {
    fun read(query: PerfQuery, filter: PerfQueryFilter, data: QueryData) {
        if (query.filters.keys.any { it in rawFilters }) {
            data.issue("aggregate_filter_unsupported", "aggregates")
            return
        }
        val history = if (query.source in setOf("auto", "history")) sources.history() else null
        val live = if (query.source in setOf("auto", "live")) sources.live() else null
        val share = Share(query, history, live)
        share.files?.let { history(share, it, filter, data) }
        earlierBoots(share, history, live, filter, data)
        live?.let { live(it, share, filter, data) }
        if (history == null && live == null) data.issue("aggregate_source_unavailable", "aggregates")
        data.populationCoverage["aggregate_event_time_scope"] = PerfQueryJson.coverageJson(data.coverage, data.complete)
    }

    private fun live(snapshot: PerfAggregateSnapshot, share: Share, filter: PerfQueryFilter, data: QueryData) {
        val query = share.query
        if (share.files == null) {
            val shared = data.coverage.issues
            data.coverage = liveCoverage(snapshot, query.fromMs, query.untilMs)
            shared.forEach { data.issue(it.code, it.source) }
        } else if (share.liveTail) {
            // The files were read up to the live minutes, which observed the rest of the period.
            val tail = liveCoverage(snapshot, share.liveFloor, query.untilMs)
            data.coverage = data.coverage.copy(
                requestedUntilMs = query.untilMs,
                observedMs = data.coverage.observedMs + tail.observedMs,
            )
        }
        accept(snapshot, share.liveFloor, share.query, filter, data)
        data.complete = data.coverage.observedMs >= query.untilMs - query.fromMs && data.coverage.issues.isEmpty()
    }

    private fun liveCoverage(snapshot: PerfAggregateSnapshot, from: Long, until: Long): PerfCoverage {
        val coverage = snapshot.coverage
        val start = maxOf(from, coverage.requestedFromMs)
        val end = minOf(until, coverage.requestedUntilMs)
        val overlap = (end - start).coerceAtLeast(0L)
        val unobserved = coverage.requestedUntilMs - coverage.requestedFromMs - coverage.observedMs
        // A gap in the clock has a position. Any other unobserved time could lie anywhere, so all of it counts against
        // the query.
        val unplaced = unobserved - skipped(coverage, coverage.requestedFromMs, coverage.requestedUntilMs)
        val known = (overlap - skipped(coverage, start, end) - unplaced.coerceAtLeast(0L)).coerceIn(0L, overlap)
        return coverage.copy(
            requestedFromMs = from,
            requestedUntilMs = until,
            observedMs = known,
            issues = coverage.issues.filter { it.overlaps(from, until) },
        )
    }

    /** How much of the time from [from] until [until] the clock's gaps skipped. */
    private fun skipped(coverage: PerfCoverage, from: Long, until: Long): Long =
        coverage.issues.filter { it.code == PERF_CLOCK_GAP }.sumOf { gap ->
            val start = maxOf(requireNotNull(gap.fromMs), from)
            (minOf(requireNotNull(gap.untilMs), until) - start).coerceAtLeast(0L)
        }

    private fun history(share: Share, history: PerfHistory, filter: PerfQueryFilter, data: QueryData) {
        val query = share.query
        val read = history.read(query.fromMs, share.filesUntil)
        try {
            data.coverage = read.coverage.copy(
                issues = read.coverage.issues.filter { it.overlaps(query.fromMs, query.untilMs) },
            )
            data.resolution = read.resolutionMs
            read.snapshots.forEach { accept(it, query.fromMs, query, filter, data) }
            data.complete = read.coverage.observedMs >= query.untilMs - query.fromMs && data.coverage.issues.isEmpty()
        } finally {
            PerfWorkBudget.release(read)
        }
    }

    /** What an earlier boot observed in the first live minute. A daemon that restarted partway through a minute leaves
     *  that minute's file holding the earlier boot's observations under their own identity, and the live recorder
     *  holds only its own, so the file answers for the others. Until Nov 11, 2026 the files were read only up to that
     *  minute, and a period measured across a restart left those observations out while the restart minute was the
     *  first one the live recorder held. */
    private fun earlierBoots(
        share: Share,
        history: PerfHistory?,
        live: PerfAggregateSnapshot?,
        filter: PerfQueryFilter,
        data: QueryData,
    ) {
        val minute = share.sharedMinute ?: return
        if (history == null || live == null) return
        val read = history.read(minute, minute + LIVE_MINUTE_MS)
        try {
            read.snapshots.filter { it.identity != live.identity }
                .forEach { accept(it, minute, share.query, filter, data) }
            // An issue with a time is what a recorder lost, and the snapshots carry their own. One without is what
            // this read could not give, except the gap: the live recorder observed that time.
            read.coverage.issues.filter { it.fromMs == null && it.code != HISTORY_GAP }
                .forEach { data.issue(it.code, it.source) }
        } finally {
            PerfWorkBudget.release(read)
        }
    }

    /** Takes the points of [snapshot] that start at [floor] or later and lie inside [query], and the issues that bear
     *  on [query]. The minutes the live recorder let go of before [floor] are the files' to answer; what it lost in
     *  them is in no file, so that counts wherever it lies. */
    private fun accept(
        snapshot: PerfAggregateSnapshot,
        floor: Long,
        query: PerfQuery,
        filter: PerfQueryFilter,
        data: QueryData,
    ) {
        data.identities.add(snapshot.identity)
        snapshot.coverage.issues.filter {
            val from = if (it.code == PERF_RETENTION_EXPIRED) maxOf(floor, query.fromMs) else query.fromMs
            it.overlaps(from, query.untilMs)
        }.forEach { data.issue(it.code, it.source) }
        data.asOf = maxOf(data.asOf, snapshot.untilMs)
        snapshot.points.forEach { point ->
            if (!filter.scope(point.scope) || elsewhere(point, floor, query)) return@forEach
            if (point.fromMs < query.fromMs || point.untilMs > query.untilMs) {
                data.issue("partial_bucket_edges_excluded", "aggregates")
                data.complete = false
                return@forEach
            }
            if (data.points.size >= MAX_POINTS) {
                data.issue("query_point_limit", "query")
                data.truncated = true
                return@forEach
            }
            // Copies outlive the source lease. Same-minute cumulative replacements overwrite.
            val key = PointKey(snapshot.identity, point.metric, point.scope, point.fromMs)
            data.points[key] = point.copy(buckets = point.buckets.toList())
            data.resolution = maxOf(data.resolution, point.untilMs - point.fromMs)
        }
    }

    /** Not this source's to answer: outside the period, or a live minute from before [floor], which the files hold. */
    private fun elsewhere(point: PerfAggregatePoint, floor: Long, query: PerfQuery): Boolean {
        val outside = point.untilMs <= query.fromMs || point.fromMs >= query.untilMs
        return outside || point.fromMs in query.fromMs until floor
    }

    /** How the files and the live recorder share a period: the files answer up to [filesUntil], the live minutes
     *  from [liveFloor]. */
    private class Share(val query: PerfQuery, history: PerfHistory?, live: PerfAggregateSnapshot?) {
        private val liveFrom: Long? = live?.takeIf { history != null }?.let(::firstMinute)

        /** Where the files stop answering: the first live minute, or the period's end when none is held. */
        val filesUntil: Long = minOf(query.untilMs, liveFrom ?: query.untilMs)

        /** The files, when some of the period is theirs to answer. */
        val files: PerfHistory? = history?.takeIf { filesUntil > query.fromMs }

        /** The earliest start of a live point that counts. */
        val liveFloor: Long = liveFrom ?: query.fromMs

        /** The first live minute, when the period holds it: the one minute whose file can hold an earlier boot's
         *  observations beside the live recorder's own. */
        val sharedMinute: Long? = liveFrom?.takeIf { it >= query.fromMs && it < query.untilMs }

        /** Whether the live minutes observed the end of a period whose start the files answered. */
        val liveTail: Boolean = files != null && liveFrom != null && liveFrom < query.untilMs

        /** The start of the unbroken run of minutes [live] holds up to its newest, or null when it holds none. An
         *  older minute it holds apart from that run waits for a write its file already has the last copy of. */
        private fun firstMinute(live: PerfAggregateSnapshot): Long? {
            val minutes = live.points.mapTo(HashSet()) { it.fromMs }
            var first = minutes.maxOrNull() ?: return null
            while (first - LIVE_MINUTE_MS in minutes) first -= LIVE_MINUTE_MS
            return first
        }
    }
}

// What the files report for time that none of them holds.
private const val HISTORY_GAP = "coverage_gap"

// Stop retained aggregate projection at 4,096 points and expose partial coverage instead of growing without bound.
internal const val MAX_POINTS = 4_096

// The live recorder keeps its aggregates in one-minute cells, each point starting on a minute.
private const val LIVE_MINUTE_MS = 60_000L
