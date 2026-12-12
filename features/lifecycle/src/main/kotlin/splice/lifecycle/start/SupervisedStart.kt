// NEW: V4-190 (2026-09-21) — the CLI's cold start is UNIT-FIRST, the same law the launch shim
// (app/src/main/dist/bin/splice-launch) carries since V4-189. `splice dashboard` and `splice restart` (and every verb that restarts
// through it: setup, add, the upgrade fallback) reach DaemonLaunch.ensureDaemon, and until this
// file that meant a raw `nohup java … daemon` whenever /health was down — which
// includes every second the supervisor unit spends restarting. Measured: 03:50:42 the unit's daemon
// stopped itself after a stalled turn path, a CLI verb from a Warp shell spawned pid 4138278 in that
// same second, and splice.service then lost the port to it five restarts running.
//
// The route is decided here so DaemonLaunch stays the composer: the unit when it exists on the box
// and no HARNESS SELECTOR points this shell at a daemon of its own; the raw spawn otherwise. The
// selector list is the shim's `unitDefaults()` byte for byte (SupervisedStartTest pins the two).
package splice.lifecycle.start

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.DaemonSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** An explicit config, binary or endpoint always selects a separate install. A launcher can also export
 *  the service's own state directory, which does not select another daemon. */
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

/** Where a cold start goes. */
internal sealed class ColdStartRoute {
    /** Start [unit] and wait for it; never spawn a daemon beside it. */
    data class Unit(val unit: String, val owner: UnitOwner? = null) : ColdStartRoute() {
        fun ownership(port: Int): UnitOwnership = owner?.of(port) ?: UnitOwnership.Ours
    }

    /** Spawn here, for the [reason] named: no unit on the box, or a selector points this shell away. */
    data class Raw(val reason: String) : ColdStartRoute()
}

/** `systemctl --user <args>` as an exit code: 0 is yes. Its output is nobody's business here — a box
 *  with no user manager answers "Failed to connect to bus" on stderr, which the shim silences and the
 *  operator must not see as if it were the cold start's own failure. */
internal fun interface Systemctl {
    operator fun invoke(args: List<String>): Int
}

/** `systemctl --user` finds the user manager through XDG_RUNTIME_DIR or DBUS_SESSION_BUS_ADDRESS. A shell
 *  outside a login session (su, sudo -u, cron, a terminal that drops both) has neither, and every user verb
 *  then fails "Failed to connect to bus": the route read that as no unit on the box, and `splice start` ran
 *  the daemon in the shell beside splice.service. The manager's runtime directory is /run/user/<uid>
 *  (pam_systemd), so a child gets it whenever the shell lacks both and the directory exists. */
internal object UserManagerBus {
    private const val RUNTIME_DIR = "XDG_RUNTIME_DIR"
    private const val BUS_ADDRESS = "DBUS_SESSION_BUS_ADDRESS"

    fun supply(
        builder: ProcessBuilder,
        runtimeRoot: Path = Path.of("/run/user"),
        uid: Int? = processUid(),
    ): ProcessBuilder {
        val env = builder.environment()
        if (uid == null || reachesBus(env)) return builder
        val dir = runtimeRoot.resolve(uid.toString())
        if (Files.isDirectory(dir)) env[RUNTIME_DIR] = dir.toString()
        return builder
    }

    private fun reachesBus(env: Map<String, String>): Boolean =
        !env[RUNTIME_DIR].isNullOrEmpty() || !env[BUS_ADDRESS].isNullOrEmpty()

    /** The owner of this process's /proc entry, its uid on Linux; null where there is no /proc (and no systemd).
     *  A failed read propagates to the caller, which runs every systemctl child inside its own failure handling. */
    private fun processUid(): Int? {
        val self = Path.of("/proc/self")
        if (!Files.exists(self)) return null
        return Files.getAttribute(self, "unix:uid") as? Int
    }
}

/** The real one: bounded, output discarded; a missing systemctl or a timeout is a non-zero answer. */
internal class JdkSystemctl(private val timeoutMs: Long = SYSTEMCTL_TIMEOUT_MS) : Systemctl {
    override fun invoke(args: List<String>): Int = Cancellables.runCatchingCancellable {
        val process = UserManagerBus.supply(ProcessBuilder(listOf("systemctl", "--user") + args))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.exitValue()
        } else {
            process.destroyForcibly()
            SYSTEMCTL_TIMED_OUT
        }
    }.getOrElse { failure ->
        HandledFailures.record("supervised_start.systemctl", failure)
        SYSTEMCTL_ABSENT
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
    internal fun route(unit: String = unitName()): ColdStartRoute {
        val candidate = candidate(unit)
        val selectors = harnessSelectors.filterNot { envReader(it).isNullOrEmpty() }
        val selector = selectors.firstOrNull { it !in STATE_SELECTORS || envReader(it).isNullOrBlank() }
            ?: selectors.firstOrNull()?.takeUnless { candidate.owner?.namesState() == true }
        if (selector != null) {
            return ColdStartRoute.Raw("$selector is set, so this shell's daemon is its own, not $unit's")
        }
        // `cat` answers "the unit exists" without starting anything; a missing systemctl is exit 127.
        if (systemctl(listOf("cat", unit)) != 0) {
            return ColdStartRoute.Raw("no $unit on this machine")
        }
        return candidate
    }

    private fun candidate(unit: String): ColdStartRoute.Unit =
        ColdStartRoute.Unit(unit, unitDaemon?.let { UnitOwner(unit, it, envReader) })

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
     *  the signal. The option naming the main process was spelled `--kill-who` before systemd 252. */
    internal fun roll(unit: String): Boolean =
        systemctl(listOf("kill", "--kill-whom=main", "--signal=HUP", unit)) == 0 ||
            systemctl(listOf("kill", "--kill-who=main", "--signal=HUP", unit)) == 0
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
