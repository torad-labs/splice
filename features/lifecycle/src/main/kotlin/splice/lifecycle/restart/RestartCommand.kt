// NEW: `splice restart` — stop the running daemon (stale or current) and cold-start it from THIS
// shell. The daemon reads api-key env vars from its own environment, so a key exported after the
// daemon booted is invisible until a restart — this verb is the documented fix for that trap
// (doctor and the launch warning both point here). In features/lifecycle since LAYOUT-01, beside the
// daemon's own restart route; every line goes through TerminalOutput and the jar through RunningJar.
package splice.lifecycle.restart

import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.config.RunningJar
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonProbe
import splice.daemonclient.DaemonSettings
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.lifecycle.start.DaemonColdStart
import splice.lifecycle.units.ListenerSocketTarget
import splice.lifecycle.units.RestartSockets
import splice.lifecycle.upgrade.CompactionWait
import splice.lifecycle.upgrade.CompactionWaitMode
import splice.lifecycle.upgrade.InflightRead
import splice.lifecycle.upgrade.JdkUpgradeInflight
import splice.topology.BootSettings
import splice.topology.RetiredSettings
import splice.topology.TopologyStatePaths

/** The `restart` verb as a cohesive unit of behavior (Kotlin style law, 2026-08-15: main sources
 *  carry no top-level functions). Every member keeps the old function's name. */
public class RestartCommand(
    private val output: TerminalOutput,
    errors: TerminalOutput,
    private val env: EnvReader,
    jar: RunningJar,
    private val coldStart: DaemonColdStart = DaemonColdStart(output, errors, env, jar),
    private val repair: ConfigRepair = ConfigRepair { false },
    checks: RestartChecks = RestartChecks(BootSettings(RetiredSettings(env))),
) {

    // The escalation ladder is a process lifecycle, not a control-plane request — it lives on
    // DaemonStop (the symmetric counterpart of DaemonLaunch), which this verb drives.
    private val daemonStop = DaemonStop(output, errors)

    /** The control port by the daemon's own TOML < state < env precedence; its corrupt-TOML
     *  diagnostic goes to [errors], because stdout belongs to the verb. */
    private val settings = DaemonSettings(errors)

    private val topologyRead = RestartTopology(output, env, repair, checks)

    /** [expectedVersion] is what the restarted daemon must report: this CLI's own, or the release an
     *  upgrade just activated (the old CLI running `splice upgrade` is not the version coming up).
     *  [waitForCompactions] false is `--now`, and the upgrade's own call, which has waited already. [sockets] hands
     *  splice's ports to systemd before a restart through splice.service, so that restart and every later one queue
     *  the requests that arrive while the daemon is down (ListenerSockets). */
    public fun restart(
        expectedVersion: String = GATEWAY_VERSION,
        waitForCompactions: Boolean = true,
        sockets: RestartSockets = RestartSockets { _, _ -> },
        now: Boolean = false,
        waitAll: Boolean = false,
    ): Boolean {
        if (now) output.line("splice: --now is no longer needed; restarting without waiting")
        // Load topology once: controlPort AND the FALLBACK head ports come from it. The head ports feed
        // the stop check so a restart never declares success while a head port is still bound (F3).
        // A file that cannot serve stops the verb here, before anything is stopped: the daemon that
        // comes back reads the same file before it boots.
        val topology = topologyRead.read() ?: return false
        val port = settings.controlPort(topology, env)

        // V4-395: before any stop or unit verb. A unit that is another home's is never this verb's to touch.
        val refusal = coldStart.foreignUnitRefusal(port)
        val targets = RestartTargets(
            listeners = topologyRead.listenerTargets(topology, port),
            controlPort = port,
            headPorts = topology.heads.values.map { it.port },
            drainSeconds = topology.server.drainSeconds,
        )
        val policy = when {
            !waitForCompactions -> WaitPolicy.NONE
            waitAll -> WaitPolicy.ALL
            else -> WaitPolicy.DEFAULT
        }
        return if (refusal == null) {
            restartOwn(targets, expectedVersion, policy, sockets)
        } else {
            output.line(refusal)
            false
        }
    }

    private enum class WaitPolicy { NONE, DEFAULT, ALL }

    private data class RestartTargets(
        val listeners: Map<String, ListenerSocketTarget>,
        val controlPort: Int,
        val headPorts: List<Int>,
        val drainSeconds: Int,
    )

    /** The daemon on [targets.controlPort] is this home's, or no unit claims it: restart it through its unit when the
     *  unit runs it, else stop it here (the head ports must free too) and cold-start. */
    private fun restartOwn(
        targets: RestartTargets,
        expectedVersion: String,
        policy: WaitPolicy,
        sockets: RestartSockets,
    ): Boolean {
        val port = targets.controlPort
        val unit = coldStart.activeUnit()
        if (unit != null) {
            val view = DaemonProbe.healthView(port)
            if (policy != WaitPolicy.NONE && view != null) {
                val mode = if (policy == WaitPolicy.ALL || view.process.launcher != SHIM_VERSION) {
                    CompactionWaitMode.ALL_REQUESTED
                } else {
                    CompactionWaitMode.STOPS_WHOLE_ONLY
                }
                CompactionWait(output, JdkUpgradeInflight(env, port)).await(mode)
            }
            sockets.prepare(unit, targets.listeners)
            return restartThroughUnit(unit, port, expectedVersion)
        }
        val stopped = stopIfRunning(
            port,
            targets.headPorts,
            policy != WaitPolicy.NONE,
            policy == WaitPolicy.ALL,
            targets.drainSeconds,
        )
        return if (stopped) {
            coldStart.ensureDaemon(port, expectedVersion).also { started ->
                if (started) output.line("splice: daemon restarted")
            }
        } else {
            false
        }
    }

    /** V4-243: the daemon is [unit]'s, so systemd restarts it. Stopping it here and then starting the
     *  unit reached a unit still active in its shutdown tail, a no-op, and the daemon's exit then
     *  waited out the unit's restart backoff (46 s at the sixth restart, 2026-09-25). systemd's stop
     *  drains the in-flight turns the way the shutdown route does, so only the compaction wait stays
     *  in restartOwn, and it runs only when a daemon answers, before the sockets are handed to systemd. */
    private fun restartThroughUnit(unit: String, port: Int, expectedVersion: String): Boolean {
        val restarted = coldStart.restartUnit(unit, port, expectedVersion)
        if (restarted) output.line("splice: daemon restarted")
        return restarted
    }

    // The env is the constructor's (the splitBrainChecks / DaemonSettings idiom) so the stop decision
    // and its message are drivable against a temp CLAUDEX_STATE_DIR — DR-174's arms drive THIS
    // function, not the helper under it.
    internal fun stopIfRunning(
        port: Int,
        tomlPorts: List<Int>,
        waitForCompactions: Boolean = true,
        waitAll: Boolean = false,
        drainSeconds: Int = 0,
    ): Boolean {
        val running = running(port) ?: return true
        val key = stopKeyOrExplain() ?: return false
        if (waitForCompactions) {
            val mode = if (waitAll) CompactionWaitMode.ALL_REQUESTED else CompactionWaitMode.ALL_NO_UNIT
            CompactionWait(output, JdkUpgradeInflight(env, port)).await(mode)
        }
        val scope = StopScope(DaemonProbe.headPorts(port, key), tomlPorts)
        scope.unseen?.let { why ->
            output.line(
                "splice: WARNING: could not enumerate this daemon's head ports ($why). The stop check " +
                    "cannot see every head the daemon runs, so a head still holding its port may go " +
                    "unnoticed and the new daemon can hit EADDRINUSE.",
            )
        }
        output.line("splice: stopping daemon $running on :$port…")
        // The daemon's own count, heads and gateway routes alike; a read that could not count is no zero.
        val inFlight = (JdkUpgradeInflight(env, port)() as? InflightRead.Count)?.turns
        return daemonStop.stopDaemon(port, key, scope.ports, drainSeconds, inFlight).also { stopped ->
            if (!stopped) output.line("splice: the daemon did not stop; terminate it manually and retry")
        }
    }

    /** How the daemon on [port] is named as it is stopped: its version, or that it is slow to answer; null when there
     *  is no splice daemon there to stop. A daemon too busy to answer /health in the probe's window is still one to
     *  stop: taken for none, the cold start after it found the port held, and the restart failed with the old daemon
     *  still serving. */
    private fun running(port: Int): String? = when (val probe = DaemonProbe.healthProbe(port)) {
        is DaemonProbe.HealthProbe.Up -> probe.view.version
        is DaemonProbe.HealthProbe.Slow -> "(slow to answer)"
        // Nothing listens, or what listens is no splice daemon: there is nothing of ours to stop.
        DaemonProbe.HealthProbe.Down, is DaemonProbe.HealthProbe.Odd -> null
    }

    /** DR-174: the stop key, or null having SAID which of the two states it is.
     *
     *  This printed "mgmt-key not found at <path>" for a key sitting at 0000 as well as for one
     *  never minted, because AdminSupport.mgmtKey collapsed both into null. The remedies are
     *  opposites — one chmod versus a re-mint the operator cannot even perform while the daemon
     *  holds the old key in memory — so an operator following the message on the unreadable path
     *  was sent to fix the wrong thing, on a verb whose whole job is to stop a running daemon. */
    private fun stopKeyOrExplain(): String? {
        val keyFile = TopologyStatePaths(env).current().mgmtKeyFile
        return when (val read = MgmtKeyFile().read(env)) {
            is MgmtKeyRead.Present -> read.key
            is MgmtKeyRead.Unreadable -> null.also {
                output.line(
                    "splice: mgmt-key at $keyFile is unreadable (${read.reason}); can't stop the " +
                        "daemon. Fix the file's permissions; it may exist, so nothing needs re-minting.",
                )
            }
            is MgmtKeyRead.Absent -> null.also {
                output.line("splice: mgmt-key not found at $keyFile; can't stop the daemon")
            }
        }
    }
}
