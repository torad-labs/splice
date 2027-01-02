package splice.usage.observability

import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfAggregateSource
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfObjectiveSet
import splice.core.perf.observation.PerfObserver
import splice.core.perf.observation.PerfTotalsSource
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.head.perf.RequestEvidenceFiles
import splice.observability.aggregate.PerfAccumulator
import splice.observability.runtime.PerfRuntimeSource
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.history.PerfEvidenceSinkSource
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfConfigProvenance
import splice.usage.perf.query.PerfObjectiveSelection
import splice.usage.perf.query.PerfQuerySources
import splice.usage.sources.PerfSourceFiles
import splice.usage.sources.observability.PerfAggregateStore
import splice.usage.sources.observability.PerfEvidenceFileSource

/** Owns local observation storage; persistence drains before readers close, and the accumulator closes last. */
internal class PerfCollection(
    private val paths: StatePaths,
    private val identity: PerfIdentity,
    private val heads: Set<String>,
    private val rows: PerfSourceFiles,
    private val enabled: Boolean,
    clock: WallClock,
    elapsed: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) : PerfAggregateSource, PerfTotalsSource, AutoCloseable {
    private val accumulator = PerfAccumulator(identity)
    private val aggregate = PerfAggregateStore(paths.perfAggregatesDir, identity, clock)
    private val evidenceFiles = RequestEvidenceFiles(paths.perfEvidenceDir, rows.kept, clock, elapsed = elapsed)
    private val evidenceStores = heads.associateWith(evidenceFiles::forHead)
    private val evidence = PerfEvidenceFileSource(
        paths.perfEvidenceDir,
        clock,
        PerfEvidenceSinkSource { evidenceStores.values.map { it.sink.status() } },
        elapsed = elapsed,
    )

    internal fun fanout(exports: PerfObserver): PerfFanout = PerfFanout(
        listOf(
            PerfFanoutTarget(accumulator),
            PerfFanoutTarget(exports),
            PerfFanoutTarget(
                PerfObserver { event -> evidenceStores[event.scope.head]?.record(event) ?: true },
                PerfLoss { head -> evidenceFiles.faultCoverage(head.takeIf { it in heads }) },
            ),
        ),
    )

    override fun snapshot(): PerfAggregateSnapshot = collected(accumulator.snapshot())

    override fun totals(): PerfAggregateSnapshot = collected(accumulator.totals())

    private fun collected(
        snapshot: PerfAggregateSnapshot,
        observedMs: Long = 0,
    ): PerfAggregateSnapshot = if (enabled) {
        snapshot
    } else {
        snapshot.copy(
            coverage = snapshot.coverage.copy(
                observedMs = observedMs,
                issues = snapshot.coverage.issues + PerfIssue("collection_disabled", "collection"),
            ),
        )
    }

    /** A read-only view over this collector, shared by control queries and alerts. */
    fun sources(
        configuration: PerfConfigHistory,
        runtime: PerfRuntimeSource? = null,
        objectives: PerfObjectiveStore? = null,
        names: PerfAccountNames = PerfAccountNames { null },
    ): Sources = Sources(configuration, runtime, objectives, names)

    internal inner class Sources(
        private val configuration: PerfConfigHistory,
        private val sampling: PerfRuntimeSource?,
        private val objectives: PerfObjectiveStore?,
        private val names: PerfAccountNames,
    ) : PerfQuerySources {
        override fun heads(): Set<String> = heads
        override fun collectionMode(): String = if (enabled) "local" else "minimal"
        override fun rows(head: String): PerfRowsSource? = rows.rowsFor(head).takeIf { head in heads }
        override fun history(): PerfHistory = aggregate
        override fun evidence(): PerfEvidenceSource = evidence
        override fun provenance(): PerfConfigProvenance = configuration
        override fun runtime(): PerfRuntimeSource? = sampling
        override fun accountNames(head: String): HeadAccountNames? = names.forHead(head)
        override fun objectiveSelection(id: String): PerfObjectiveSelection? = objectives?.selection(id)
        override fun objective(id: String): PerfObjectiveSet? = objectives?.objective(id)
        override fun objectiveCohort(id: String): Map<String, String>? = objectives?.cohort(id)

        // A live query retains its observed interval even when collection is disabled.
        override fun live(): PerfAggregateSnapshot = accumulator.snapshot().let { snapshot ->
            collected(snapshot, snapshot.coverage.observedMs)
        }
    }

    public fun start() {
        if (enabled) aggregate.openWriter()
        if (enabled) heads.forEach { evidenceFiles.startCoverage(it, identity.bootId) }
    }

    public fun checkpoint(phase: PerfWorkPhase.Lease) {
        val admission = PerfWorkBudget.acquireWithOutcome(TELEMETRY_SNAPSHOT_BYTES)
        val lease = admission.lease
        if (lease == null) {
            val refusal = requireNotNull(admission.refusal)
            aggregate.rejectCheckpoint(
                reason = "snapshot_memory",
                requestedBytes = refusal.requestedBytes,
                targetBytes = TELEMETRY_SNAPSHOT_BYTES,
                leasedBytes = refusal.accounting.leasedBytes,
            )
            return
        }
        // One minute page bounds each detached handoff while retaining the accumulator's full query snapshot.
        lease.use {
            val page = accumulator.checkpointPage() ?: return@use
            var accepted = false
            try {
                accepted = aggregate.appendOwned(page, it, phase) { durable ->
                    accumulator.settleCheckpointPage(page, durable)
                }
            } finally {
                // A synchronous refusal or exception has no asynchronous completion callback.
                if (!accepted) accumulator.settleCheckpointPage(page, durable = false)
            }
        }
    }

    /** Drains the bounded dirty-minute backlog during shutdown under one shared deadline. Without a [phase] nothing
     *  more can be written, and the backlog is reported as unflushed. */
    internal fun checkpointFinal(phase: PerfWorkPhase.Lease?, settle: PerfSettle = PerfSettle(Long.MAX_VALUE)) {
        if (phase == null) {
            aggregate.reportUnflushedPages(accumulator.pendingCheckpointPages)
            return
        }
        PerfCheckpointDrain(
            accumulator = accumulator,
            aggregate = aggregate,
            checkpointPath = paths.perfAggregatesDir.resolve(AGGREGATE_CHECKPOINT_FILE),
            phase = phase,
            checkpointPass = PerfCheckpointPass(::checkpoint),
        ).drain(settle.leftMs())
    }

    public fun checkpointCoverage() { evidenceFiles.checkpointCoverage() }

    internal fun diagnostics(
        configuration: PerfConfigHistory,
        observer: PerfFanout,
        cleanup: PerfCleanup,
    ): PerfStatusSnapshot {
        val sinks = listOf(
            accumulator.status(),
            aggregate.status(),
            evidenceFiles.coverageSink.status(),
            configuration.writes.status(),
        ) + evidenceStores.values.take(MAX_DIAGNOSTIC_HEADS).map { it.sink.status() }
        val issues = buildList {
            if (!enabled) add("collection_disabled")
            if (observer.failures.get() > 0) add("observer_failure")
            if (observer.dropped.get() > 0) add("observer_drop")
            if (evidenceStores.size > MAX_DIAGNOSTIC_HEADS) add("sink_status_truncated")
            if (sinks.any { it.failed > 0 || it.dropped > 0 }) add("sink_loss")
            addAll(cleanup.issues())
        }
        return PerfStatusSnapshot(sinks, aggregate.costs.snapshot(), evidence.costs.snapshot(), issues)
    }

    internal fun closePersistence(
        cleanup: PerfCleanup,
        settle: PerfSettle = PerfSettle(Long.MAX_VALUE),
    ): Unit = cleanup.finish(
        { cleanup.run("evidence_stop") { if (enabled) heads.forEach { evidenceFiles.stopCoverage(it) } } },
        {
            cleanup.run("evidence_flush") {
                val settled = AsyncFileIo.awaitDirectory(paths.perfEvidenceDir, settle.leftMs())
                if (!settled) cleanup.failed("evidence_unsettled")
            }
        },
        { cleanup.run("evidence") { evidenceFiles.close(settle.leftMs()) } },
        { cleanup.run("aggregate") { aggregate.close(settle.leftMs()) } },
    )

    /** Readers/exporters have already drained; only now can their source reservation be released. */
    override fun close() { accumulator.close() }
}

// Reserve 2 MiB for snapshot construction; refusal records loss instead of borrowing unbounded memory.
private const val TELEMETRY_SNAPSHOT_BYTES = 2L * 1_024 * 1_024
private const val AGGREGATE_CHECKPOINT_FILE = "checkpoint.json"

// Report at most sixty head sink statuses and mark truncation to bound the status projection.
private const val MAX_DIAGNOSTIC_HEADS = 60
