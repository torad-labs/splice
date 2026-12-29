package splice.control.mcp.hosted

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

// why: one minute between idle sweeps bounds maintenance churn; active requests and streams retain their leases.
private const val SWEEP_PERIOD_S = 60L

/** The host's periodic idle maintenance, distinct from request handling or stopping the host. */
internal fun interface McpIdleSweep {
    fun run()
}

/** Owns the host's scheduled idle-maintenance task and stops it before hosted processes are closed. */
internal class McpSweeper(private val sweep: McpIdleSweep) {
    private var executor: ScheduledExecutorService? = null

    /** One sweep however often this is called. */
    @Synchronized
    fun start() {
        if (executor != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { task ->
            Executors.defaultThreadFactory().newThread(task).apply {
                name = "mcp-host-sweep"
                isDaemon = true
            }
        }
        exec.scheduleAtFixedRate(
            {
                HandledFailures.recordResult(
                    Cancellables.runCatchingCancellable { sweep.run() },
                    "mcp.sweeper.idle_sweep",
                )
            },
            SWEEP_PERIOD_S,
            SWEEP_PERIOD_S,
            TimeUnit.SECONDS,
        )
        executor = exec
    }

    @Synchronized
    fun stop() {
        executor?.shutdownNow()
        executor = null
    }
}
