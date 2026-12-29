package splice.usage.observability

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.Cancellables
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.ConfigService
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** Settles producers and owns the final checkpoint phase through cancellation-safe dependent-owner cleanup. */
internal class PerfTelemetryShutdown(
    private val io: CoroutineDispatcher,
    private val schedule: PerfTelemetrySchedule,
    private val config: ConfigService,
) {
    suspend fun close(
        stopDelivery: PerfCloseAction,
        stopExport: PerfExportStop,
        settle: PerfSettle,
        closeOwners: PerfPhaseClose,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_TOTAL_MS)
        val caller = currentCoroutineContext()
        withContext(NonCancellable + io) {
            try {
                schedule.finish(config, stopDelivery, min(PRODUCER_STOP_MS, remainingMs(deadline)))
            } catch (failure: IOException) {
                caller.ensureActive()
                throw failure
            }
            stopExport.close(min(EXPORT_CLOSE_MS, remainingMs(deadline)))
            // A periodic checkpoint keeps the phase until its write has landed. When slow storage holds that write, the
            // owners close without a final checkpoint: failing here would fail the daemon's hand-over with it.
            // Kept from inside the wait: a wait that runs out just as the phase is granted answers null.
            var phase: PerfWorkPhase.Lease? = null
            withTimeoutOrNull(settle.leftMs(min(PRODUCER_STOP_MS, remainingMs(deadline)))) {
                phase = PerfWorkPhase.checkpoint()
            }
            phase.use {
                Cancellables.withCleanup({ closeOwners.close(it) }) { caller.ensureActive() }
            }
        }
        caller.ensureActive()
    }

    private fun remainingMs(deadline: Long): Long =
        TimeUnit.NANOSECONDS.toMillis((deadline - System.nanoTime()).coerceAtLeast(0L))
}

internal fun interface PerfExportStop {
    fun close(timeoutMs: Long): Boolean
}

internal fun interface PerfPhaseClose {
    /** [phase] is null when a checkpoint in flight did not give it back in time. */
    fun close(phase: PerfWorkPhase.Lease?)
}

// why: Bound final exporter close to twenty seconds after producer stop before releasing dependent owners.
private const val EXPORT_CLOSE_MS = 20_000L
private const val SHUTDOWN_TOTAL_MS = PRODUCER_STOP_MS + EXPORT_CLOSE_MS
