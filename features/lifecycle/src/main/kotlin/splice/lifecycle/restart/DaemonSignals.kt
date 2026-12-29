// NEW: which process holds a daemon's port, and how a signal reaches it (LAYOUT-01). The stop ladder
// in DaemonStop decides WHEN to signal; this file answers WHO and HOW. Both halves came here with the
// restart verb: the port-scoped lookup from app's DaemonBoundary (only the CLI's stop ladder ever
// called it) and SignalSend from app's CliPorts (HD-22, wave 4b).
package splice.lifecycle.restart

import splice.core.install.HostSystem
import splice.core.terminal.TerminalOutput
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HealthProbe
import splice.daemonclient.HealthProcess
import splice.storage.process.LinuxProc
import splice.storage.process.ProcessOutcome
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStderr
import java.nio.file.Path

/**
 * Delivers one signal to the daemon process — `destroy()` (TERM) or `destroyForcibly()` (KILL).
 *
 * The BOOLEAN is the whole reason this is a seam rather than a hardcoded call. Both returns used to
 * be discarded while the preceding line already told the operator the signal had been sent, so an
 * undelivered TERM read as "the daemon did not stop" with no hint that nothing was ever signalled.
 * False means not delivered, and the escalation ladder is required to say so.
 */
internal fun interface SignalSend {
    operator fun invoke(handle: ProcessHandle): Boolean
}

/** The process at the beginning of a standalone restart, before even the compaction wait. The port can
 *  pass to a successor without ever becoming free. A health PID identifies a candidate, not authority to
 *  signal it: the same handle must still own the port and match the daemon command at escalation. */
internal data class StopTarget(
    val port: Int,
    val version: String,
    val process: HealthProcess?,
    val handle: ProcessHandle?,
    val sharedListener: Boolean,
    val cooperativeOnly: Boolean = false,
    val legacyLock: Path? = null,
) {
    val pid: Long? = process?.pid ?: handle?.pid()
}

/** How [host] lists the processes listening on a port: macOS has no `ss`. */
internal class PortLookup(
    host: HostSystem = HostSystem(),
    val tool: String = if (host.os == HostSystem.Os.MAC) "/usr/sbin/lsof" else "ss",
) {
    private val mac = host.os == HostSystem.Os.MAC
    private val pid = Regex(if (mac) "(?m)^(\\d+)$" else "pid=(\\d+)")

    fun command(port: Int): List<String> = if (mac) {
        listOf(tool, "-nP", "-iTCP:$port", "-sTCP:LISTEN", "-t")
    } else {
        listOf(tool, "-ltnpH", "( sport = :$port )")
    }

    /** Whether [outcome] is how this tool says that nobody listens. */
    fun foundNone(outcome: ProcessOutcome.Exited): Boolean = mac && outcome.stdout.isBlank()

    /** The processes named in what [command] printed. */
    fun pids(printed: String): List<Long> =
        pid.findAll(printed).map { found -> found.groupValues[1].toLong() }.distinct().toList()
}

/** The splice daemon holding a port, found through [lookup] and scoped by its command line so a signal
 *  never reaches another process on the box. [errors] hears when the lookup itself fails. */
internal class DaemonPortOwner(
    private val errors: TerminalOutput,
    private val runner: ProcessRunner = ProcessRunner(),
    val lookup: PortLookup = PortLookup(),
) {

    /** A busy or older daemon may not supply a PID. In that case only the original socket owner can be
     *  a signal target; never discover one for the first time after asking for shutdown. */
    fun running(port: Int): StopTarget? {
        val probe = DaemonProbe.healthProbe(port)
        val version = when (probe) {
            is HealthProbe.Up -> probe.view.version ?: return null
            is HealthProbe.Slow -> "(slow to answer)"
            HealthProbe.Down, is HealthProbe.Odd -> return null
        }
        val process = (probe as? HealthProbe.Up)?.view?.process
        val pid = process?.pid
        // A busy listener may still be shared by the supervisor and two generations. None is ours to pick.
        val owners = if (pid == null) pidsOnPort(port) else emptyList()
        val candidate = if (pid == null) soleDaemon(owners) else ProcessHandle.of(pid).orElse(null)
        return StopTarget(port, version, process, candidate, sharedListener = owners.size > 1)
    }

    fun stillOnPort(target: StopTarget): ProcessHandle? =
        target.handle?.takeIf { it.isAlive && it == soleDaemon(pidsOnPort(target.port)) }

    /** A 0.3.x daemon predates the health PID. Only its original, unshared socket owner holding the
     *  selected installation’s daemon lock can receive a cooperative shutdown, never a signal. */
    fun ownsLegacyLock(target: StopTarget, lock: Path): Boolean {
        if (!target.version.startsWith("0.3.") || !target.process?.launcher.isNullOrBlank()) return false
        val handle = stillOnPort(target) ?: return false
        return LinuxProc().holdsWriteLock(handle.pid(), lock) && handle.isAlive
    }

    private fun soleDaemon(owners: List<Long>): ProcessHandle? {
        val pid = owners.singleOrNull() ?: return null
        return ProcessHandle.of(pid).orElse(null)?.takeIf { ph ->
            val cmd = ph.info().commandLine().orElse("")
            cmd.contains("daemon") && (cmd.contains("splice.jar") || cmd.contains("app-all.jar"))
        }
    }

    private fun pidsOnPort(port: Int): List<Long> = when (
        val outcome = runner.run(
            ProcessRequest(
                command = lookup.command(port),
                timeoutMs = LOOKUP_TIMEOUT_MS,
                stderr = ProcessStderr.DISCARD,
            ),
        )
    ) {
        // A lookup that failed may have listed only some of the owners. lsof also exits 1 when nobody listens.
        is ProcessOutcome.Exited -> if (outcome.code == 0 || lookup.foundNone(outcome)) {
            lookup.pids(outcome.stdout)
        } else {
            errors.line("[daemon] port->pid lookup via ${lookup.tool} failed (exit ${outcome.code})")
            emptyList()
        }
        is ProcessOutcome.TimedOut -> {
            errors.line("[daemon] port->pid lookup via ${lookup.tool} failed (timed out)")
            emptyList()
        }
        is ProcessOutcome.Failed -> {
            // An empty list and "the tool is missing / refused" read identically to the stop ladder, which is
            // the 2026-07-18 shape exactly: say which one happened.
            val why = SafeFailureText.render(outcome.cause)
            errors.line("[daemon] port->pid lookup via ${lookup.tool} failed ($why)")
            emptyList()
        }
    }
}

// why: either tool answers in milliseconds; a bound prevents a stuck socket lookup from stalling the stop ladder.
private const val LOOKUP_TIMEOUT_MS = 15_000L
