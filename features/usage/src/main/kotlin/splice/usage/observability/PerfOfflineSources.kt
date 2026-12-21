package splice.usage.observability

import splice.core.GATEWAY_VERSION
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfObjectiveSet
import splice.core.util.Cancellables
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfConfigProvenance
import splice.usage.perf.query.PerfObjectiveSelection
import splice.usage.perf.query.PerfQuerySources
import splice.usage.sources.PerfRowsFileSource
import splice.usage.sources.observability.PerfAggregateStore
import splice.usage.sources.observability.PerfEvidenceFileSource

/** Offline diagnostic constructors acquire no aggregate writer and never change its crash marker. */
public class PerfOfflineSources(
    private val paths: StatePaths,
    private val keys: Set<String>,
) : PerfQuerySources, AutoCloseable {
    private val clock = WallClock(System::currentTimeMillis)
    private val aggregate =
        PerfAggregateStore(
            paths.perfAggregatesDir,
            PerfIdentity("offline", "unknown", GATEWAY_VERSION, "unknown"),
            clock,
        )
    private val evidence = PerfEvidenceFileSource(paths.perfEvidenceDir, clock)
    private val configuration = PerfConfigHistory(paths.perfConfigurationFile)
    private val objectives = PerfObjectiveStore(paths.perfObjectivesFile)
    private val rows = keys.associateWith { PerfRowsFileSource(paths.perfStatsFile(it), paths.perfArchiveDir) }

    override fun heads(): Set<String> = keys
    override fun rows(head: String): PerfRowsSource? = rows[head]
    override fun history(): PerfHistory = aggregate
    override fun evidence(): PerfEvidenceSource = evidence
    override fun provenance(): PerfConfigProvenance = configuration
    override fun objectiveSelection(id: String): PerfObjectiveSelection? = objectives.selection(id)
    override fun objective(id: String): PerfObjectiveSet? = objectives.objective(id)
    override fun objectiveCohort(id: String): Map<String, String>? = objectives.cohort(id)

    override fun close() {
        Cancellables.withCleanup({ objectives.close() }) {
            Cancellables.withCleanup({ configuration.close() }) { aggregate.close() }
        }
    }
}
