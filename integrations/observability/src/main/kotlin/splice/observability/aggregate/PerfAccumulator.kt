package splice.observability.aggregate

import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfAggregateSource
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfMetricRegistry
import splice.core.perf.observation.PerfMetricType
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfObserver
import splice.core.perf.observation.PerfProvenance
import splice.core.perf.observation.PerfSinkStatus
import splice.core.perf.observation.PerfTotalsSource

/** Locked bounded minute aggregates. Record and snapshot do no I/O and allocate no coroutine work. */
public class PerfAccumulator(identity: PerfIdentity) :
    PerfObserver,
    PerfAggregateSource,
    PerfTotalsSource,
    AutoCloseable {
    private val identity = PerfProvenance.bounded(identity)
    private val lock = Any()
    private val memory = PerfMemoryAccount()
    private var closed = false
    private val timeline = PerfTimeline()
    private val cells = PerfCells(memory)
    private val running = PerfRunningTotals(memory)
    private val gauges = PerfGaugeBook(cells, memory)
    private val scopes = PerfScopeBudget(memory)
    private val lifecycle = PerfLifecycle(cells, running, gauges, scopes, memory)
    private val gaugePreview = PerfGaugePreview()
    private val checkpointCoverage = object : PerfCheckpointCoverage {
        override fun measure(view: PerfCells, from: Long, until: Long): PerfCoverage {
            val observedFrom = maxOf(from, timeline.first)
            val observedUntil = minOf(until, timeline.last + 1)
            return PerfCoverage(
                from,
                until,
                minOf(
                    timeline.observed,
                    observedUntil - observedFrom - timeline.skippedWithin(observedFrom, observedUntil),
                ).coerceAtLeast(0L),
                // The page outlives this process, so it carries only what bears on its own minute. Its minute is held
                // whole, whatever the recorder has let go of, so retention has no part in it.
                issues(view).filter { it.overlaps(from, until) },
                listOf(status()),
            )
        }
    }
    private val checkpointPages = PerfCheckpointPages(identity, cells, gauges, timeline, checkpointCoverage)
    private val usageSeen = PerfRecentIds(memory)
    private var observed = 0L
    private var accepted = 0L
    private var mismatched = 0L
    private var recordingDrops = 0L
    private val troubles = PerfMinuteIssues()
    private val tallies = listOf(
        PerfLifetimeCount("cardinality_overflow") { scopes.exceeded },
        PerfLifetimeCount("gauge_overflow") { gauges.dropped },
        PerfLifetimeCount("active_handle_overflow") { lifecycle.dropped },
        PerfLifetimeCount("terminal_without_start") { lifecycle.orphanTerminals },
        PerfLifetimeCount("memory_budget_exhausted") { memory.rejected },
        PerfLifetimeCount("observation_dropped") { recordingDrops },
    )

    override fun record(observation: PerfObservation): Boolean = synchronized(lock) {
        observed++
        when {
            closed -> false
            observation.stamp.identity != identity -> {
                mismatched++
                troubles.mark("identity_mismatch", observation.stamp.wallMs)
                false
            }
            else -> accumulate(observation)
        }
    }

    override fun snapshot(): PerfAggregateSnapshot = synchronized(lock) {
        if (closed) return unavailableSnapshot("collector_closed")
        if (!PerfMemoryBudget.beginSnapshot()) return unavailableSnapshot("snapshot_busy")
        try {
            snapshotState()
        } finally {
            PerfMemoryBudget.endSnapshot()
        }
    }

    /** Counters and histograms since this accumulator started, and every gauge's latest reading. */
    override fun totals(): PerfAggregateSnapshot = synchronized(lock) {
        if (closed) return unavailableSnapshot("collector_closed")
        if (!PerfMemoryBudget.beginSnapshot()) return unavailableSnapshot("snapshot_busy")
        try {
            val until = if (accepted == 0L) 0L else timeline.last + 1
            // A series past the cap is missing from the totals for good, and from no minute.
            val overflow = running.dropped.takeIf { it > 0 }?.let { PerfIssue("series_overflow", ACCUMULATOR, it) }
            PerfAggregateSnapshot(
                identity,
                timeline.first,
                until,
                running.points(timeline.first, until) + gauges.latest(until),
                PerfCoverage(
                    timeline.first,
                    timeline.last,
                    timeline.observed,
                    listOfNotNull(overflow) + issues(cells) + retention(cells),
                    listOf(status()),
                ),
            )
        } finally {
            PerfMemoryBudget.endSnapshot()
        }
    }

    /** Detaches one fair, bounded dirty-minute page for durable checkpointing. */
    public fun checkpointPage(): PerfAggregateSnapshot? = synchronized(lock) {
        if (closed) return null
        if (accepted > 0L) gaugePreview.advance(cells, gauges, accepted, timeline.last)
        checkpointPages.capture(accepted > 0L)
    }

    /** A dirty minute is cleared only after its exact page generation is durably written. */
    public fun settleCheckpointPage(page: PerfAggregateSnapshot, durable: Boolean): Unit = synchronized(lock) {
        checkpointPages.settle(page, durable)
    }

    override fun close(): Unit = synchronized(lock) {
        if (!closed) {
            closed = true
            cells.clear()
            running.clear()
            checkpointPages.clear()
            gauges.clear()
            scopes.clear()
            lifecycle.clear()
            usageSeen.clear()
            memory.close()
        }
    }

    private fun snapshotState(): PerfAggregateSnapshot {
        val copy = cells.copy()
        gauges.preview(copy, timeline.last)
        val until = if (accepted == 0L) 0L else timeline.last + 1
        val points = copy.points(until)
        val from = points.minOfOrNull { it.fromMs } ?: timeline.first
        val observedFrom = maxOf(from, timeline.first)
        return PerfAggregateSnapshot(
            identity,
            from,
            until,
            points,
            // From the first observation to the last: a window of whole minutes between them is observed in full.
            PerfCoverage(
                observedFrom,
                timeline.last,
                timeline.last - observedFrom - timeline.skippedWithin(observedFrom, timeline.last),
                issues(copy) + retention(copy),
                listOf(status()),
            ),
        )
    }

    private fun unavailableSnapshot(code: String): PerfAggregateSnapshot = PerfAggregateSnapshot(
        identity,
        timeline.first,
        timeline.last,
        emptyList(),
        PerfCoverage(timeline.first, timeline.last, 0, listOf(PerfIssue(code, ACCUMULATOR)), listOf(status())),
    )

    /** The recorder has already checked every dimension, link and value, and gives each observation once. */
    private fun accumulate(event: PerfObservation): Boolean {
        val at = if (event.kind == PerfEventKind.USAGE_RECORDED) {
            timeline.attributed(event.stamp)
        } else {
            // An arrival brings two clock reads of its caller, the wall clock last, so a pause between them would read
            // as a sleep. Every other stamp reads the wall clock first.
            if (event.kind != PerfEventKind.REQUEST_ARRIVED) timeline.resume(event.stamp)?.let(::skip)
            timeline.advance(event.stamp)
        }
        cells.expire(timeline.last)
        gaugePreview.advance(cells, gauges, accepted, timeline.last)
        val recorded = recordAt(event, at)
        tallies.forEach { it.place(at, troubles) }
        return recorded
    }

    private fun recordAt(event: PerfObservation, at: Long): Boolean {
        if (!lifecycle.record(event, at)) return false
        accepted++
        val recordUsage = acceptUsage(event)
        var recorded = true
        event.values.forEach { (metric, value) ->
            if (recordUsage || !PerfMetricRegistry.isUsageMetric(metric)) {
                recorded = recordValue(event, metric, value, at) && recorded
            }
        }
        return recorded
    }

    /** Gauges held their readings up to the gap and take them up again after it; nothing was read in between. */
    private fun skip(gap: PerfClockSpan) {
        gaugePreview.advance(cells, gauges, accepted, gap.fromMs)
        gauges.skip(gap)
        gaugePreview.skip(gap)
    }

    private fun acceptUsage(event: PerfObservation): Boolean =
        event.values.keys.none(PerfMetricRegistry::isUsageMetric) ||
            usageSeen.add(event.links.requestId ?: event.stamp.observationId)

    private fun recordValue(event: PerfObservation, metric: String, value: Double, at: Long): Boolean {
        if (metric == "self_dropped") recordingDrops += value.toLong()
        // First-content values travel in live observations; their distribution is recorded only at request terminal.
        if (PerfMetricRegistry.isBoundaryTiming(metric) && event.kind != PerfEventKind.REQUEST_FINISHED) return true
        if (event.kind == PerfEventKind.REQUEST_ADMITTED && metric == "queue_wait_ms") return true
        val scope = scopes.bound(metric, lifecycle.valueScope(event))
        return if (PerfMetricRegistry.definition(metric)?.type == PerfMetricType.GAUGE) {
            val recorded = gauges.set(metric, scope, value, at)
            if (at < timeline.last) gaugePreview.markLate(cells, at, timeline.last)
            recorded
        } else {
            running.add(metric, scope, value)
            cells.add(metric, scope, at, value)
        }
    }

    /** Each names the time it bears on, but for a recorder that has observed nothing at all. */
    private fun issues(view: PerfCells): List<PerfIssue> {
        val clock = timeline.gaps.map { it.issue(PERF_CLOCK_GAP) } +
            timeline.disagreements.map { it.issue("clock_discontinuity") }
        val none = if (accepted == 0L) listOf(PerfIssue("no_observations", ACCUMULATOR)) else emptyList()
        return view.issues.list() + troubles.list() + clock + none
    }

    /** The minutes the recorder no longer holds. Unlike a loss, their files can still answer for them. */
    private fun retention(view: PerfCells): List<PerfIssue> = listOfNotNull(
        view.expiredBefore?.let {
            PerfIssue(
                PERF_RETENTION_EXPIRED,
                ACCUMULATOR,
                detail = "Intervals before $it expired",
                fromMs = Long.MIN_VALUE,
                untilMs = it,
            )
        },
    )

    public fun status(): PerfSinkStatus = synchronized(lock) {
        PerfSinkStatus(
            ACCUMULATOR, observed, accepted, accepted, mismatched, observed - accepted - mismatched,
            0, null, if (accepted > 0) timeline.last else null,
        )
    }

    /** Number of retained dirty pages still awaiting a durable checkpoint. */
    public val pendingCheckpointPages: Int
        get() = synchronized(lock) { cells.dirtyPages.count() }
}

/** The issue code of the minutes the recorder let go of. */
public const val PERF_RETENTION_EXPIRED: String = "retention_expired"

internal const val ACCUMULATOR = "accumulator"
