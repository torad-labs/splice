package splice.usage.observability

import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfObjectiveSet
import splice.observability.aggregate.PerfAccumulator
import splice.observability.runtime.PerfRuntimeSource
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.RequestProjects
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfConfigProvenance
import splice.usage.perf.query.PerfObjectiveSelection
import splice.usage.perf.query.PerfQuerySources
import splice.usage.sources.PerfSourceFiles
import splice.usage.sources.observability.PerfAggregateStore
import splice.usage.sources.observability.PerfEvidenceFileSource

public class PerfLiveSources(
    private val keys: Set<String>,
    private val rows: PerfSourceFiles,
    private val aggregate: PerfAggregateStore,
    private val accumulator: PerfAccumulator,
    private val evidence: PerfEvidenceFileSource,
    private val configuration: PerfConfigHistory,
) : PerfQuerySources {
    public var enabled: Boolean = true
    public var runtimeSource: PerfRuntimeSource? = null
    public var objectives: PerfObjectiveStore? = null
    public var projects: RequestProjects? = null
    public var names: PerfAccountNames? = null

    override fun heads(): Set<String> = keys
    override fun collectionMode(): String = if (enabled) "local" else "minimal"
    override fun rows(head: String): PerfRowsSource? = rows.rowsFor(head).takeIf { head in keys }
    override fun history(): PerfHistory = aggregate
    override fun evidence(): PerfEvidenceSource = evidence
    override fun provenance(): PerfConfigProvenance = configuration
    override fun runtime(): PerfRuntimeSource? = runtimeSource
    override fun accountNames(head: String): HeadAccountNames? = names?.forHead(head)
    override fun objectiveSelection(id: String): PerfObjectiveSelection? = objectives?.selection(id)
    override fun objective(id: String): PerfObjectiveSet? = objectives?.objective(id)
    override fun objectiveCohort(id: String): Map<String, String>? = objectives?.cohort(id)
    override fun live(): PerfAggregateSnapshot = accumulator.snapshot().let { snapshot ->
        if (enabled) {
            snapshot
        } else {
            snapshot.copy(
                coverage = snapshot.coverage.copy(
                    issues = snapshot.coverage.issues + PerfIssue("collection_disabled", "collection"),
                ),
            )
        }
    }
}

public fun interface PerfAccountNames {
    public fun forHead(head: String): HeadAccountNames?
}
