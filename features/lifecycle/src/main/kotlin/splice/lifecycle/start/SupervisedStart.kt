// One unit-first route for the CLI and the launcher's ensure-launch request.
package splice.lifecycle.start

import splice.core.util.EnvReader
import splice.daemonclient.DaemonSettings
import splice.lifecycle.process.SystemctlClient
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** An explicit config or binary always selects a separate install. A launcher can also export the service's own
 *  state directory and control port, which do not select another daemon. */
internal val harnessSelectors: List<String> = listOf(
    "SPLICE_CONFIG",
    "XDG_CONFIG_HOME",
    "SPLICE_JAR",
    "SPLICE_SHARE_DIR",
    "SPLICE_STATE_DIR",
    "CLAUDEX_STATE_DIR",
    "SPLICE_CONTROL_PORT",
    "CONTROL_PROXY_PORT",
    "CONTROL_PORT",
)

private val STATE_SELECTORS = setOf("SPLICE_STATE_DIR", "CLAUDEX_STATE_DIR")

private val PORT_SELECTORS = setOf("SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT")

private const val AMBIENT_CONFIG_SELECTOR = "XDG_CONFIG_HOME"

/** Where a cold start goes. */
internal sealed class ColdStartRoute {
    /** Start [unit] and wait for it. A wrapper replacement applies only to [stalePid] on this route. */
    data class Unit(val unit: String, val owner: UnitOwner? = null, val stalePid: Long? = null) : ColdStartRoute() {
        fun ownership(port: Int): UnitOwnership = owner?.of(port) ?: UnitOwnership.Ours

        fun separateHome(port: Int?): Boolean = port != null && owner?.separateHome(port) == true

        fun refusalFor(port: Int, doing: String): String? {
            val foreign = ownership(port) as? UnitOwnership.Foreign ?: return null
            return "splice: not $doing $unit: ${foreign.reason}. Nothing was stopped, started or restarted. " +
                "For a separate daemon, set SPLICE_CONFIG and an isolated SPLICE_CONTROL_PORT."
        }
    }

    data class Refused(val reason: String) : ColdStartRoute()

    /** Spawn here, for the [reason] named: no unit on the box, or a selector points this shell away. */
    data class Raw(val reason: String) : ColdStartRoute()
}

/** `systemctl --user <args>` as an exit code: 0 is yes. Its output is nobody's business here — a box
 *  with no user manager answers "Failed to connect to bus" on stderr, which the shim silences and the
 *  operator must not see as if it were the cold start's own failure. */
internal fun interface Systemctl {
    operator fun invoke(args: List<String>): Int

    fun knows(unit: String): Boolean = invoke(listOf("cat", unit)) == 0
}

/** The real one: bounded, output discarded; a missing systemctl or a timeout is a non-zero answer. */
internal class JdkSystemctl(
    private val timeoutMs: Long = SYSTEMCTL_TIMEOUT_MS,
    private val client: SystemctlClient = SystemctlClient(),
) : Systemctl {
    override fun invoke(args: List<String>): Int =
        client.status(args, timeoutMs, "supervised_start.systemctl", SYSTEMCTL_TIMED_OUT, SYSTEMCTL_ABSENT)

    /** Unlike cat, show asks the running manager. A unit file on disk alone cannot own a listener. */
    override fun knows(unit: String): Boolean {
        val query = listOf("show", "--property=LoadState", "--value", unit)
        val state = client.output(query, timeoutMs, "supervised_start.load_state")?.trim()
        return !state.isNullOrEmpty() && state != "not-found"
    }
}

/** The supervisor unit a cold start routes to: the operator's SPLICE_SUPERVISOR_UNIT (default
 *  splice.service), read when a route is asked for. A test names its own unit here, so it never loads
 *  this host's config. */
internal fun interface SupervisorUnitName {
    operator fun invoke(): String
}

/** [restarter] runs `systemctl restart`, which blocks until the unit's daemon has drained and
 *  stopped, so it carries a longer deadline than [systemctl]'s millisecond verbs. [unitDaemon] names the
 *  daemon a unit runs so [ownership] can tell whose it is (V4-395, UnitOwnership.kt); null skips that
 *  check, and [HostSupervisedStart] always supplies the real reader. [unitState] says what the unit is doing, so
 *  [active] can tell a unit that is starting or stopping its daemon from one at rest. The type is public so
 *  [DaemonColdStart]'s one constructor can take it; only this module can build one or call it. */
public class SupervisedStart internal constructor(
    private val systemctl: Systemctl,
    private val envReader: EnvReader,
    private val settings: DaemonSettings,
    private val restarter: Systemctl = systemctl,
    private val unitName: SupervisorUnitName = SupervisorUnitName { settings.supervisorUnit(envReader) },
    private val unitDaemon: UnitDaemonReader? = null,
    private val unitState: UnitActiveState? = null,
) {
    /** [unit] is the operator's SPLICE_SUPERVISOR_UNIT (default splice.service), resolved at the
     *  call so a diagnostic that never cold-starts never loads the topology for it. */
    internal fun route(
        unit: String = unitName(),
        port: Int? = null,
        stateDir: Path? = null,
        wrapper: Boolean = false,
        existingOnly: Path? = null,
    ): ColdStartRoute {
        val candidate = candidate(unit, stateDir, existingOnly)
        val selector = separateSelector(candidate.owner)
        if (selector != null) return isolated(candidate, selector, port)
        if (!systemctl.knows(unit)) return ColdStartRoute.Raw("no user manager serving $unit")
        // A named head in another HOME on its own port is private even without an explicit selector.
        return if (wrapper && candidate.separateHome(port)) {
            ColdStartRoute.Raw("$unit belongs to a different HOME on another port")
        } else {
            candidate
        }
    }

    /** The first selector that names a daemon of its own. A state selector that repeats the unit's state root, a port
     *  selector that repeats its control port, and the ambient XDG_CONFIG_HOME when it resolves to the file the
     *  unit's daemon reads, name nothing new; every other selector, SPLICE_CONFIG included, is a deliberate choice
     *  of a separate install. */
    private fun separateSelector(owner: UnitOwner?): String? =
        harnessSelectors.filterNot { envReader(it).isNullOrEmpty() }.firstOrNull { !repeatsUnit(it, owner) }

    private fun repeatsUnit(selector: String, owner: UnitOwner?): Boolean = when (selector) {
        in STATE_SELECTORS -> !envReader(selector).isNullOrBlank() && owner?.namesState() == true
        in PORT_SELECTORS -> owner?.namesPort(envReader(selector)) == true
        AMBIENT_CONFIG_SELECTOR -> owner?.namesConfig(LaunchTargets(envReader).configFile) == true
        else -> false
    }

    /** A selector does not grant permission to replace a service on the selected port. This includes
     *  older launchers that advertise neither a launcher marker nor a PID. */
    private fun isolated(candidate: ColdStartRoute.Unit, selector: String, port: Int?): ColdStartRoute {
        val unit = candidate.unit
        val mayServe = port != null && candidate.owner?.mayServe(port) == true
        return if (mayServe && systemctl.knows(unit)) {
            ColdStartRoute.Refused(
                "splice: $selector selects a separate daemon, but $unit may own :$port. " +
                    "Set SPLICE_CONTROL_PORT to an isolated port. Nothing was stopped, started or restarted.",
            )
        } else {
            ColdStartRoute.Raw("$selector is set, so this shell's daemon is its own, not $unit's")
        }
    }

    private fun candidate(
        unit: String,
        stateDir: Path? = null,
        existingOnly: Path? = null,
    ): ColdStartRoute.Unit {
        val owner = unitDaemon?.let {
            val reader = existingOnly?.let(it::forExisting) ?: it
            UnitOwner(unit, reader, envReader, stateDir ?: TopologyStatePaths(envReader).current().stateDir)
        }
        return ColdStartRoute.Unit(unit, owner)
    }

    /** V4-395: whether [unit] runs the daemon this shell is about to act on, on [port]. [route] refuses a
     *  shell that names another daemon by an env selector; a home that sets none reaches the everyday unit
     *  through it, so a restart also asks this before it touches the unit. */
    internal fun ownership(unit: String, port: Int): UnitOwnership = candidate(unit).ownership(port)

    /** `systemctl --user start [unit]`: true when systemd accepted the start job. On a unit waiting
     *  out its restart backoff, systemd takes a manual start as "restart now" (service_start in
     *  systemd 257); on a unit that is still ACTIVE it is a no-op, and the daemon's exit that follows
     *  waits the whole backoff. That is why a restart of the unit's own daemon goes through [restart]
     *  and never stops the daemon and then starts the unit (V4-243). */
    internal fun start(unit: String): Boolean = systemctl(listOf("start", unit)) == 0

    /** V4-243: whether [unit] holds the daemon on the port: it runs one, or is bringing one up or down. Only a unit at
     *  rest (inactive, failed) holds none, and a daemon on the port is then another's, for the verb to stop itself.
     *  Nov 21, 2026: this asked `is-active`, which says no for a unit that is starting or stopping its daemon, and a
     *  restart in either window stopped the unit's own daemon by signal (UnitActiveState.kt). Where the state cannot
     *  be read, and for a caller that plays systemctl by exit codes alone, it still asks `is-active`. */
    internal fun active(unit: String): Boolean {
        val state = unitState?.invoke(unit) ?: return systemctl(listOf("is-active", "--quiet", unit)) == 0
        return state != UNIT_STATE_INACTIVE && state != UNIT_STATE_FAILED
    }

    /** V4-243: `systemctl --user restart [unit]`. systemd stops the daemon with SIGTERM, which drains
     *  its in-flight turns through the same daemon.stop() the shutdown route runs, then starts it at
     *  once; a manual restart also resets the unit's restart counter, so no backoff is waited out.
     *  Returns when the restart job is done, which is why it runs on [restarter]. */
    internal fun restart(unit: String): Boolean = restarter(listOf("restart", unit)) == 0

    /** #523: SIGHUP to [unit]'s main process, the launcher that supervises the daemon: it starts the next daemon
     *  beside the running one, and the running one hands over and finishes its answers. True when systemd delivered
     *  the signal. The option naming the main process was spelled `--kill-who` before systemd 252, which refuses the
     *  newer spelling; a systemctl that ran out of time may have delivered it, so that one is not asked again. */
    internal fun roll(unit: String): Boolean {
        val answer = systemctl(listOf("kill", "--kill-whom=main", "--signal=HUP", unit))
        if (answer == 0 || answer == SYSTEMCTL_TIMED_OUT) return answer == 0
        return systemctl(listOf("kill", "--kill-who=main", "--signal=HUP", unit)) == 0
    }
}

// why: `systemctl --user cat|start` answer in milliseconds; a manager that hangs longer than this is
// not one to wait on, and the raw route is the answer a box without a manager already gets.
internal const val SYSTEMCTL_TIMEOUT_MS = 15_000L

// why: `systemctl --user restart` returns only once the daemon has drained and stopped (its own halt
// floor is 57 s) and the new one has started; 120 s sits above systemd's default 90 s stop timeout, so
// a stop that overruns is systemd's to end, not this deadline's.
internal const val UNIT_RESTART_TIMEOUT_MS = 120_000L

// why: the shell's own code for a command that hit its deadline, so a log reader sees a familiar number.
private const val SYSTEMCTL_TIMED_OUT = 124

// why: the shell's own code for a command that is not there, so a log reader sees a familiar number.
private const val SYSTEMCTL_ABSENT = 127
