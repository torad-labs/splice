package splice.usage.testing

import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.util.EnvReader
import splice.observability.runtime.PerfWorkPhase
import splice.storage.io.PerfWorkBudget
import splice.usage.observability.PerfNativeProfiler
import splice.usage.sources.observability.PerfAggregateStore
import java.nio.file.Path

fun installedProfiler(env: EnvReader): Path? = PerfNativeProfiler.installed(env)

fun PerfAggregateStore.appendCheckpoint(
    snapshot: PerfAggregateSnapshot,
    lease: PerfWorkBudget.Lease,
    phase: PerfWorkPhase.Lease,
    settled: (Boolean) -> Unit,
): Boolean = appendOwned(snapshot, lease, phase) { settled(it) }
