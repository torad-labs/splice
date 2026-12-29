package splice.codemode.nativehost

import kotlinx.coroutines.CompletableDeferred
import splice.codemode.host.PoolLimits
import splice.codemode.nativehost.sessions.NativeLogicalSession
import splice.codemode.nativehost.sessions.STALE_NATIVE_CELL_ERROR
import splice.codemode.nativehost.trace.NativeStartTiming
import splice.core.topology.CODE_MODE_CELL_RESERVE_MB
import splice.core.topology.CODE_MODE_HEAPS_PER_CELL
import splice.core.topology.CODE_MODE_HOST_RESERVE_MB
import splice.upstream.failure.CodeModeCapacityException
import splice.upstream.failure.CodeModeToolException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// why: Operator memory settings use binary MiB, matching the native session heap byte limit.
private const val NATIVE_MIB: Long = 1_024L * 1_024

// why: Each configured worker previously represented four engine slots; retain that admission ceiling.
private const val NATIVE_CELLS_PER_WORKER: Int = 4

/** Reservations remain attached to yielded cells and are released only when their execution ends. */
internal class NativeCellAdmission(private val limits: PoolLimits, cellHeapMb: Int) {
    init {
        require(cellHeapMb > 0) { "Native cell heap must be positive" }
    }

    val heapBytes: Long = Math.multiplyExact(cellHeapMb.toLong(), NATIVE_MIB)
    private val cellBytes = Math.addExact(heapBytes * CODE_MODE_HEAPS_PER_CELL, CODE_MODE_CELL_RESERVE_MB * NATIVE_MIB)
    private val budget = Math.multiplyExact(limits.memoryBudgetMb, NATIVE_MIB)
    private val slots = Math.multiplyExact(limits.maxWorkers, NATIVE_CELLS_PER_WORKER)
    private val maxCells = minOf(slots.toLong(), (budget - CODE_MODE_HOST_RESERVE_MB * NATIVE_MIB) / cellBytes).toInt()
    private val leases = ConcurrentHashMap.newKeySet<NativeCellLease>()

    init {
        // A pool with no cell would refuse every script as if a running one had taken its place.
        require(maxCells > 0) {
            "Code mode cannot run any script: a $cellHeapMb MiB heap (quirks.code_mode_heap) needs a memory " +
                "budget of at least ${CODE_MODE_HOST_RESERVE_MB + cellBytes / NATIVE_MIB} MiB, " +
                "and quirks.code_mode_memory_mb is ${limits.memoryBudgetMb}"
        }
    }

    /** Closing a reclaimed cell abandons its operation asynchronously. Wait for that release, not
     *  for an executing or yielded script, before deciding whether another cell must be reclaimed. */
    suspend fun reserve(): NativeCellLease {
        while (true) {
            val closing = synchronized(this) {
                if (leases.size < maxCells) return reserveNow()
                leases.firstOrNull { it.retiring } ?: return reserveNow()
            }
            closing.released.await()
        }
    }

    private fun reserveNow(): NativeCellLease {
        NativeStartTiming.record("tool_admission_depth", 0.0)
        NativeStartTiming.record("tool_admission_capacity", maxCells.toDouble())
        NativeStartTiming.record("tool_occupied_cells", leases.size.toDouble())
        if (leases.size >= maxCells) {
            throw CodeModeCapacityException(
                "Native code-mode capacity reached: ${leases.size}/$maxCells live cells; " +
                    "${limits.memoryBudgetMb} MiB memory budget (quirks.code_mode_memory_mb), " +
                    "$slots worker slots (quirks.code_mode_workers)",
            )
        }
        return NativeCellLease(this).also(leases::add)
    }

    fun release(lease: NativeCellLease) {
        leases.remove(lease)
    }

    @Synchronized
    fun measurements(): Map<String, Double> = mapOf(
        "runtime_tools_active" to leases.size.toDouble(),
        "runtime_tool_capacity" to maxCells.toDouble(),
        "runtime_tool_queued" to 0.0,
    )

    @Synchronized
    fun closeAll() {
        ArrayList(leases).forEach(NativeCellLease::close)
    }
}

internal class NativeCellLease(private val admission: NativeCellAdmission) : AutoCloseable {
    private val closed = AtomicBoolean()

    @Volatile var retiring = false

    val released = CompletableDeferred<Unit>()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            admission.release(this)
            released.complete(Unit)
        }
    }
}

internal data class NativePendingStart(
    val host: NativeConnection,
    val sessionId: String,
    val operation: NativeOperation,
)

internal data class NativePreparedSession(
    val owner: NativeLogicalSession,
    val binding: NativeSessionBinding,
) {
    val host: NativeConnection get() = binding.host
    val sessionId: String get() = binding.id
}

internal data class NativeSessionBinding(val host: NativeConnection, val id: String, val generation: ULong = 1uL) {
    // Both the host counter and generation restart at one, even on a logical session reopen.
    // The model sees an opaque handle; the host and its callbacks still use the original wire id.
    private val prefix = "g$generation:${UUID.randomUUID()}:"

    fun publicCellId(cellId: String): String = prefix + cellId

    /** An id in no handle's form was never given out. On a session's first host Codex passes such an id through and the
     *  host has no such cell; on a later host Codex calls it stale, as [remoteCellId] does. */
    fun namesNoCell(cellId: String): Boolean = generation == 1uL && !HANDLE.containsMatchIn(cellId)

    fun remoteCellId(cellId: String): String {
        if (!cellId.startsWith(prefix)) throw CodeModeToolException(STALE_NATIVE_CELL_ERROR)
        return cellId.removePrefix(prefix)
    }
}

// The form of [NativeSessionBinding.publicCellId], from any session or run of splice.
private val HANDLE = Regex("^g\\d+:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}:")
