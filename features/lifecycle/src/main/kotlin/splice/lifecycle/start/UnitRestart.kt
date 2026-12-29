// NEW: the supervisor-unit half of DaemonLaunch: restart a unit (V4-243, #523 rolling handover), and
// wait for the daemon a unit starts to answer /health. Split from DaemonLaunch, which keeps the cold-start
// argv and the ensureDaemon composer, so neither grows past the size a reader can hold.
package splice.lifecycle.start

import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.daemonclient.DaemonHealth
import splice.daemonclient.HealthView
import java.time.Duration

/** Runs before a unit is restarted whole, whether the next daemon did not take over from process [from] or could not
 *  have: what that restart would cut and a hand-over would have kept is waited for here. */
internal fun interface BeforeWholeRestart {
    operator fun invoke(from: Long?)
}

internal class UnitRestart(
    private val output: TerminalOutput,
    private val health: DaemonHealth,
    private val supervised: SupervisedStart,
    private val budget: Duration,
    private val pollIntervalMs: Long,
) {
    val budgetSeconds: Long get() = budget.seconds

    /** V4-243: systemd restarts [unit] (stop with SIGTERM, which drains, then start at once, the
     *  restart counter reset), and the daemon must then answer with [expectedVersion]. Stopping the
     *  daemon here and starting the unit after is the path that waited out the unit's backoff: the
     *  start reached a unit still active in its shutdown tail, a no-op, and the exit then waited
     *  46 s at the sixth automatic restart (2026-09-25). */
    fun restart(
        unit: String,
        port: Int,
        expectedVersion: String,
        stalePid: Long? = null,
        beforeWhole: BeforeWholeRestart = BeforeWholeRestart {},
    ): Boolean {
        val view = health.healthView(port)
        if (stalePid != null) staleVerdict(unit, port, expectedVersion, stalePid, view)?.let { return it }
        val serving = view?.process
        return when {
            serving?.launcher != SHIM_VERSION -> {
                beforeWhole(serving?.pid)
                restartWhole(unit, port, expectedVersion)
            }
            rolled(unit, port, expectedVersion, serving.pid) -> true
            // After the handover wait the stale generation may no longer be the one serving.
            stalePid != null -> {
                output.line("splice: the next daemon did not take over; not restarting $unit from a launch")
                false
            }
            else -> {
                output.line("splice: the next daemon did not take over; restarting $unit instead")
                beforeWhole(serving.pid)
                restartWhole(unit, port, expectedVersion)
            }
        }
    }

    /** A restart qualified by the stale generation's pid acts only while that generation still answers:
     *  null means it does and the restart goes on. */
    private fun staleVerdict(
        unit: String,
        port: Int,
        expectedVersion: String,
        stalePid: Long,
        view: HealthView?,
    ): Boolean? = when {
        view?.version == expectedVersion -> true
        view?.process?.pid != stalePid -> {
            output.line("splice: not restarting $unit: pid $stalePid no longer answers on :$port")
            false
        }
        else -> null
    }

    private fun restartWhole(unit: String, port: Int, expectedVersion: String): Boolean {
        output.line(
            "splice: restarting $unit; a running turn ends with the restart line, and new requests wait for " +
                "the next daemon…",
        )
        val up = supervised.restart(unit) && waitForVersion(port, expectedVersion)
        if (!up) {
            output.line(
                "splice: $unit did not come back answering /health with $expectedVersion within ${budgetSeconds}s. " +
                    "See: systemctl --user status $unit; journalctl --user -u $unit -n 50",
            )
        }
        return up
    }

    /** #523: the restart that cuts no answer in the middle. The daemon on [port] runs under the launcher's
     *  supervisor, so [unit] is signalled to start the next daemon beside it; the running one hands over and
     *  finishes what it is answering. Done when another process than [from] answers /health with
     *  [expectedVersion]. */
    private fun rolled(unit: String, port: Int, expectedVersion: String, from: Long?): Boolean {
        output.line(
            "splice: starting the next daemon beside the running one; the change applies as soon as it answers. " +
                "An answer or compaction already arriving finishes on the running one, except on a Muse command " +
                "or a local runtime that pins conversations to slots. A turn not yet answering ends with the " +
                "restart line and Claude Code sends it again; new requests go to the next daemon…",
        )
        return supervised.roll(unit) && waitFor {
            val view = health.healthView(port) ?: return@waitFor false
            view.version == expectedVersion && view.process.pid != null && view.process.pid != from
        }
    }

    fun waitForVersion(port: Int, expectedVersion: String): Boolean = waitFor { health.daemonUp(port, expectedVersion) }

    private inline fun waitFor(answered: () -> Boolean): Boolean {
        val started = System.nanoTime()
        while (Duration.ofNanos(System.nanoTime() - started) < budget) {
            if (answered()) return true
            Thread.sleep(pollIntervalMs)
        }
        return answered()
    }
}
