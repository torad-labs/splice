package splice.observability.aggregate

import splice.core.perf.observation.PerfObservationLimits.ALLOCATABLE_BYTES
import splice.core.perf.observation.PerfObservationLimits.HEADROOM_BYTES
import splice.core.perf.observation.PerfObservationLimits.OBSERVATION_MEMORY_LIMIT_BYTES
import splice.core.perf.observation.PerfObservationLimits.OBSERVATION_SNAPSHOT_BYTES
import java.lang.ref.WeakReference

/** Process-wide resource accounting only; this object never owns an active recorder or its observations. */
internal object PerfMemoryBudget {
    private data class Owner(val reference: WeakReference<PerfMemoryAccount>, var bytes: Long)
    private val owners = HashMap<Long, Owner>()
    private var nextId = 0L
    private var reserved = 0L
    private var snapshotActive = false

    @Synchronized
    fun status(): PerfMemoryStatus = PerfMemoryStatus(
        reserved,
        ALLOCATABLE_BYTES,
        OBSERVATION_MEMORY_LIMIT_BYTES,
        snapshotActive,
        OBSERVATION_SNAPSHOT_BYTES,
        HEADROOM_BYTES,
    )

    @Synchronized
    fun open(account: PerfMemoryAccount): Long? {
        collectReleased()
        if (owners.size >= MAX_ACCUMULATOR_OWNERS || reserved + BASE_BYTES > ALLOCATABLE_BYTES) return null
        val id = ++nextId
        owners[id] = Owner(WeakReference(account), BASE_BYTES)
        reserved += BASE_BYTES
        return id
    }

    @Synchronized
    fun reserve(id: Long?, bytes: Long): Boolean {
        val owner = owners[id] ?: return false
        if (reserved + bytes > ALLOCATABLE_BYTES) collectReleased()
        if (reserved + bytes > ALLOCATABLE_BYTES) return false
        owner.bytes += bytes
        reserved += bytes
        return true
    }

    @Synchronized
    fun release(id: Long?, bytes: Long) {
        val owner = owners[id] ?: return
        val released = minOf(bytes, owner.bytes - BASE_BYTES).coerceAtLeast(0)
        owner.bytes -= released
        reserved -= released
    }

    @Synchronized
    fun close(id: Long?) {
        owners.remove(id)?.let { reserved -= it.bytes }
    }

    @Synchronized
    fun beginSnapshot(): Boolean {
        if (snapshotActive) return false
        snapshotActive = true
        return true
    }

    @Synchronized
    fun endSnapshot() {
        snapshotActive = false
    }

    private fun collectReleased() {
        owners.entries.removeIf { (_, owner) ->
            val released = owner.reference.get() == null
            if (released) reserved -= owner.bytes
            released
        }
    }

    // why: Empty accumulators still retain maps and bookkeeping that must consume process-wide admission.
    private const val BASE_BYTES = 4096L

    // why: Bound weak-owner accounting itself even when individual accumulators retain almost no observations.
    private const val MAX_ACCUMULATOR_OWNERS = 256
}

/** Pure scalar inspection; does not collect released owners, generate a snapshot, or reserve memory. */
public object PerfObservationBudget {
    public fun status(): PerfMemoryStatus = PerfMemoryBudget.status()
}

public data class PerfMemoryStatus(
    val reservedBytes: Long,
    val allocatableLimitBytes: Long,
    val totalLimitBytes: Long,
    val snapshotActive: Boolean,
    val snapshotReserveBytes: Long,
    val headroomBytes: Long,
)
