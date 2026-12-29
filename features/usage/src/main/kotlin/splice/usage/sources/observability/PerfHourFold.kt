package splice.usage.sources.observability

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfScope
import java.io.IOException

/**
 * Streaming hour reduction keeps one minute decode and bounded cells, boots and issues, never sixty decoded minutes.
 *
 * A cell is charged what a held point takes ([PerfHistorySize.held]). Charged a flat 2 KiB and its text, the fold
 * held some 900 cells, and an hour of a machine running ten commands across two boots has 1,348 (Nov 9, 2026):
 * that hour never folded.
 */
internal class PerfHourFold(private val hour: Long) {
    private val identities = LinkedHashMap<PerfIdentity, HourIdentity>()
    private var bytes = 0L

    fun add(file: PerfHistoryFile) {
        file.snapshots.forEach(::addSnapshot)
    }

    private fun addSnapshot(snapshot: PerfAggregateSnapshot) {
        val state = identities.getOrPut(snapshot.identity) {
            charge(PerfHistorySize.held(snapshot.identity))
            HourIdentity()
        }
        state.covered = (state.covered + snapshot.coverage.observedMs).coerceAtMost(PERF_HOUR_MS)
        for (issue in snapshot.coverage.issues) {
            if (state.issues.size < MAX_HOUR_ISSUES && state.issues.add(issue)) charge(PerfHistorySize.held(issue))
        }
        for (point in snapshot.points) {
            val key = point.metric to point.scope
            val previous = state.points[key]
            if (previous == null) {
                charge(PerfHistorySize.held(point) + PERF_READ_CELL_OVERHEAD)
                state.points[key] = point.copy(fromMs = hour)
            } else {
                state.points[key] = PerfPoints.merge(previous, point)
            }
        }
    }

    private fun charge(added: Long) {
        bytes += added
        if (bytes > MAX_HOUR_BYTES) throw IOException("aggregate hour memory limit")
    }

    fun result(): PerfHistoryFile = PerfHistoryFile(
        resolutionMs = PERF_HOUR_MS,
        fromMs = hour,
        snapshots = identities.map { (identity, state) ->
            PerfAggregateSnapshot(
                identity,
                hour,
                hour + PERF_HOUR_MS,
                state.points.values.toList(),
                PerfCoverage(hour, hour + PERF_HOUR_MS, state.covered, state.issues.toList()),
            )
        },
    )

    private class HourIdentity {
        val points = LinkedHashMap<Pair<String, PerfScope>, PerfAggregatePoint>()
        val issues = LinkedHashSet<PerfIssue>()
        var covered = 0L
    }
}

// Limit what an hour reduction holds to 2 MiB while streaming and releasing individual minute files.
private const val MAX_HOUR_BYTES = 2L * 1_024 * 1_024

// Retain sixty-four distinct coverage issues a boot so reduction cannot accumulate unbounded diagnostic detail.
private const val MAX_HOUR_ISSUES = 64
