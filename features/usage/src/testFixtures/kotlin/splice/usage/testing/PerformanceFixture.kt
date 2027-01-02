package splice.usage.testing

import kotlinx.serialization.json.JsonObject
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfIdentity
import splice.core.util.ElapsedClock
import splice.core.util.EnvReader
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.observability.runtime.PerfWorkPhase
import splice.storage.io.PerfWorkBudget
import splice.usage.observability.PerfNativeProfiler
import splice.usage.perf.history.PerfEvidenceCursorRequest
import splice.usage.perf.history.PerfEvidenceQuery
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.sources.observability.PerfAggregateStore
import splice.usage.sources.observability.PerfEvidenceFileSource
import java.nio.file.Path

fun installedProfiler(env: EnvReader): Path? = PerfNativeProfiler.installed(env)

// Benchmark receipts identify the production producer, not its test harness.
val aggregateWriterClass: Class<*> get() = PerfAggregateStore::class.java

class AggregateFixture(directory: Path, identity: PerfIdentity, clock: WallClock) : AutoCloseable {
    private val store = PerfAggregateStore(directory, identity, clock)
    val history: PerfHistory get() = store
    val costs get() = store.costs
    fun openWriter() = store.openWriter()
    fun status() = store.status()
    fun append(snapshot: PerfAggregateSnapshot) = store.append(snapshot)
    fun appendCheckpoint(
        snapshot: PerfAggregateSnapshot,
        lease: PerfWorkBudget.Lease,
        phase: PerfWorkPhase.Lease,
        settled: (Boolean) -> Unit,
    ): Boolean = store.appendOwned(snapshot, lease, phase) { settled(it) }

    override fun close() = store.close()
}

class EvidenceFixture(
    directory: Path,
    clock: WallClock,
    elapsed: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    private val files = PerfEvidenceFileSource(directory, clock, elapsed = elapsed)
    val source: PerfEvidenceSource get() = files
    val costs get() = files.costs

    fun page(query: PerfEvidenceQuery, size: Int, consume: (Int, Boolean, JsonObject) -> Unit) {
        files.page(PerfEvidenceCursorRequest(query, pageSize = size)).use { page ->
            consume(page.observations.size, page.nextCursor != null, page.metadata)
        }
    }
}
