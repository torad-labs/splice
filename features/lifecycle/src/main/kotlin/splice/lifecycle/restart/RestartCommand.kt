// NEW: `splice restart` — stop the running daemon (stale or current) and cold-start it from THIS
// shell. The daemon reads api-key env vars from its own environment, so a key exported after the
// daemon booted is invisible until a restart — this verb is the documented fix for that trap
// (doctor and the launch warning both point here). In features/lifecycle since LAYOUT-01, beside the
// daemon's own restart route; every line goes through TerminalOutput and the jar through RunningJar.
package splice.lifecycle.restart

import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.topology.ServerAddress
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonProbe
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.lifecycle.start.ColdStartRoute
import splice.lifecycle.start.DaemonColdStart
import splice.lifecycle.start.LastLaunch
import splice.lifecycle.start.LaunchTarget
import splice.lifecycle.start.LaunchTargets
import splice.lifecycle.start.RestartRoute
import splice.lifecycle.start.WarmLaunch
import splice.lifecycle.units.ListenerSocketTarget
import splice.lifecycle.units.RestartSockets
import splice.lifecycle.upgrade.CompactionWait
import splice.lifecycle.upgrade.CompactionWaitMode
import splice.lifecycle.upgrade.InflightRead
import splice.lifecycle.upgrade.JdkUpgradeInflight
import splice.lifecycle.upgrade.RetiredDaemonWait
import splice.storage.config.RunningJar
import splice.storage.config.StatePaths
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

    private val locations = LaunchTargets(env)

    private val topologyRead = RestartTopology(output, env, repair, checks)

    /** [expectedVersion] is what the restarted daemon must report: this CLI's own, or the release an
     *  upgrade just activated (the old CLI running `splice upgrade` is not the version coming up).
     *  [waitForCompactions] false is the upgrade's own call, which has waited already; [now] waits for none either. [sockets] hands
     *  splice's ports to systemd before a restart through splice.service, so that restart and every later one queue
     *  the requests that arrive while the daemon is down (ListenerSockets). */
    public fun restart(
        expectedVersion: String = GATEWAY_VERSION,
        waitForCompactions: Boolean = true,
        sockets: RestartSockets? = null,
        now: Boolean = false,
        waitAll: Boolean = false,
        leaveOutBroken: Boolean = false,
    ): RestartResult {
        if (now) output.line("splice: --now is no longer needed; restarting without waiting")
        val waits = waitForCompactions && !now
        val topology = topologyRead.read() ?: return RestartResult.FAILED
        val choice = permission(topology, leaveOutBroken)
        return when (choice) {
            RestartChoice.NEEDS_ANSWER -> RestartResult.NEEDS_ANSWER
            RestartChoice.STAY -> RestartResult.FAILED
            RestartChoice.FIX -> if (repair.offer()) {
                restart(expectedVersion, waits, sockets, waitAll = waitAll)
            } else {
                RestartResult.FAILED
            }
            RestartChoice.GO -> result(start(topology, expectedVersion, waits, sockets, waitAll))
        }
    }

    private fun result(started: Boolean): RestartResult = if (started) RestartResult.DONE else RestartResult.FAILED

    private fun permission(topology: Topology, leaveOutBroken: Boolean): RestartChoice {
        if (leaveOutBroken || topology.off.isEmpty()) return RestartChoice.GO
        val port = locations.of(topology).controlPort
        val serving = DaemonProbe.healthView(port) ?: return RestartChoice.GO
        val losing = RestartParts().newlyOff(topology.off, serving.topology.switchedOff)
        if (losing.isEmpty()) return RestartChoice.GO
        output.line("splice: a restart would leave out:")
        losing.forEach { output.line("  - " + it.text()) }
        val answer = repair.beforeRestart()
        if (answer == RestartChoice.NEEDS_ANSWER) {
            output.line("splice: run splice restart --leave-out-broken or splice check-config --fix")
        }
        return answer
    }

    private fun start(
        topology: Topology,
        expectedVersion: String,
        waitForCompactions: Boolean,
        sockets: RestartSockets?,
        waitAll: Boolean,
    ): Boolean {
        val location = locations.of(topology)
        val targets = targets(topology, location)
        val policy = when {
            !waitForCompactions -> WaitPolicy.NONE
            waitAll -> WaitPolicy.ALL
            else -> WaitPolicy.DEFAULT
        }
        return when (val route = coldStart.restartRoute(location.controlPort, location)) {
            is RestartRoute.Refused -> {
                output.line(route.reason)
                false
            }
            is RestartRoute.Managed -> restartManaged(route.start.unit, targets, expectedVersion, policy, sockets)
            is RestartRoute.Standalone -> restartStandalone(route.start, targets, expectedVersion, policy)
        }
    }

    /** The wrapper asks for this build, not an unconditional restart. Resolve ownership before even accepting a
     *  warm listener, then carry that route and the first observed process through replacement. */
    public fun ensureLaunch(): LaunchTarget? {
        val warm = WarmLaunch(env)
        val topology = topologyRead.attempt().getOrElse { failure ->
            return useRunning(warm.last(), failure)
        }
        val location = locations.of(topology)
        val port = location.controlPort
        val route = when (val choice = coldStart.restartRoute(port, location, wrapper = true)) {
            is RestartRoute.Selected -> choice
            is RestartRoute.Refused -> {
                output.line(choice.reason)
                return null
            }
        }
        val serving = daemonStop.running(port)
        val current = serving?.version == GATEWAY_VERSION
        val up = current || launch(topology, location, serving, route)
        if (up) warm.remember(location, serving?.process.takeIf { current })
        return location.takeIf { up }
    }

    private fun launch(
        topology: Topology,
        location: LaunchTarget,
        serving: StopTarget?,
        route: RestartRoute.Selected,
    ): Boolean = if (serving?.process == null) {
        coldStart.ensureOn(route.start, location.controlPort, GATEWAY_VERSION)
    } else {
        replaceStale(route, targets(topology, location), serving)
    }

    private fun recoveryLocation(last: LastLaunch?): LaunchTarget = last?.target ?: locations.of(null)

    private fun useRunning(last: LastLaunch?, failure: Throwable): LaunchTarget? {
        val location = recoveryLocation(last)
        val refusal = coldStart.existingRefusal(location, locations.configFile)
        if (refusal != null) {
            output.line("$refusal Run splice check-config --fix.")
            return null
        }
        val serving = daemonStop.running(location.controlPort)
        output.line("splice: the last edit to splice.toml is not in use: ${SafeFailureText.render(failure)}")
        val owned = last?.owns(serving?.process) != false
        val usable = serving?.version == GATEWAY_VERSION && owned &&
            MgmtKeyFile().read(location.state.mgmtKeyFile) is MgmtKeyRead.Present
        val message = when {
            usable -> "This session runs on the settings already loaded."
            serving == null -> "Splice is not running and cannot start with this file."
            serving.version != GATEWAY_VERSION -> "${serving.version} is running. Cannot start $GATEWAY_VERSION."
            !owned -> "Cannot verify the listener on :${location.controlPort} belongs to ${location.stateDir}."
            else -> "Cannot read the running daemon's management key in ${location.stateDir}."
        }
        output.line("splice: $message Fix the file with: splice check-config --fix")
        return location.takeIf { usable }
    }

    private fun replaceStale(route: RestartRoute.Selected, targets: RestartTargets, serving: StopTarget): Boolean {
        val pid = serving.process?.pid
        val original = when {
            pid != null -> serving.copy(cooperativeOnly = true)
            route is RestartRoute.Standalone -> daemonStop.legacyTarget(serving, targets.state.daemonLockFile)
            else -> null
        }
        if (original == null) {
            output.line(
                "splice: the daemon on :${targets.controlPort} (${serving.version}) answers /health without its " +
                    "process id, so a launch cannot tell which process it would replace; run splice restart",
            )
            return false
        }
        output.line("splice: replacing stale daemon ${serving.version} with $GATEWAY_VERSION…")
        return when (route) {
            is RestartRoute.Managed ->
                coldStart.ensureOn(route.start.copy(stalePid = checkNotNull(pid)), targets.controlPort, GATEWAY_VERSION)
            is RestartRoute.Standalone ->
                restartStandalone(route.start, targets, GATEWAY_VERSION, WaitPolicy.NONE, original)
        }
    }

    private fun targets(topology: Topology, location: LaunchTarget): RestartTargets = RestartTargets(
        listeners = topologyRead.listenerTargets(topology, location.controlPort),
        server = topology.server.address,
        controlPort = location.controlPort,
        state = location.state,
        headPorts = topology.heads.values.map { it.port },
        drainSeconds = topology.server.drainSeconds,
    )

    private enum class WaitPolicy { NONE, DEFAULT, ALL }

    private data class RestartTargets(
        val listeners: Map<String, ListenerSocketTarget>,
        val server: ServerAddress?,
        val controlPort: Int,
        val state: StatePaths,
        val headPorts: List<Int>,
        val drainSeconds: Int,
    )

    /** Only the unit can replace its daemon: stopping it here would race systemd and its inherited listeners. */
    private fun restartManaged(
        unit: String,
        targets: RestartTargets,
        expectedVersion: String,
        policy: WaitPolicy,
        sockets: RestartSockets?,
    ): Boolean {
        sockets?.refusal(unit, targets.server)?.let { why ->
            output.line("splice: not restarting $unit: $why")
            return false
        }
        val port = targets.controlPort
        val compactions = CompactionWait(output, JdkUpgradeInflight(env, port, keyFile = targets.state.mgmtKeyFile))
        val view = DaemonProbe.healthView(port)
        if (policy != WaitPolicy.NONE && view != null) {
            // An older launcher, or ports systemd does not hold as splice.toml names them, stops the daemon whole.
            val handsOver = view.process.launcher == SHIM_VERSION &&
                sockets?.stopsDaemon(unit, targets.listeners) != true
            val mode = if (policy == WaitPolicy.ALL || !handsOver) {
                CompactionWaitMode.ALL_REQUESTED
            } else {
                CompactionWaitMode.STOPS_WHOLE_ONLY
            }
            compactions.await(mode)
        }
        sockets?.prepare(unit, targets.listeners)
        val restarted = coldStart.restartUnit(unit, port, expectedVersion) { from ->
            // The wait above left out what a hand-over keeps, and the unit's restart cuts it.
            if (policy != WaitPolicy.NONE) {
                RetiredDaemonWait(output).await(from, DaemonProbe.healthView(port)?.process?.pid)
                compactions.await(CompactionWaitMode.ALL_REQUESTED)
            }
        }
        if (restarted) output.line("splice: daemon restarted")
        return restarted
    }

    private fun restartStandalone(
        route: ColdStartRoute,
        targets: RestartTargets,
        expectedVersion: String,
        policy: WaitPolicy,
        serving: StopTarget? = daemonStop.running(targets.controlPort),
    ): Boolean {
        val port = targets.controlPort
        val stopped = stopIfRunning(serving, targets.headPorts, policy, targets.drainSeconds, targets.state)
        return if (stopped) {
            coldStart.ensureOn(route, port, expectedVersion).also { started ->
                if (started) output.line("splice: daemon restarted")
            }
        } else {
            false
        }
    }

    internal fun stopIfRunning(port: Int, tomlPorts: List<Int>, waitForCompactions: Boolean = true): Boolean {
        val policy = if (waitForCompactions) WaitPolicy.DEFAULT else WaitPolicy.NONE
        return stopIfRunning(daemonStop.running(port), tomlPorts, policy, drainSeconds = 0)
    }

    private fun stopIfRunning(
        serving: StopTarget?,
        tomlPorts: List<Int>,
        policy: WaitPolicy,
        drainSeconds: Int,
        state: StatePaths = TopologyStatePaths(env).current(),
    ): Boolean {
        val running = serving ?: return true
        val port = running.port
        val key = if (daemonStop.refused(running)) null else stopKeyOrExplain(state)
        if (key == null) return false
        val active = JdkUpgradeInflight(env, port, keyFile = state.mgmtKeyFile)
        if (policy != WaitPolicy.NONE) {
            val mode = if (policy == WaitPolicy.ALL) {
                CompactionWaitMode.ALL_REQUESTED
            } else {
                CompactionWaitMode.ALL_NO_UNIT
            }
            CompactionWait(output, active).await(mode)
        }
        val scope = StopScope(DaemonProbe.headPorts(port, key), tomlPorts)
        scope.unseen?.let { why ->
            output.line(
                "splice: WARNING: could not enumerate this daemon's head ports ($why). The stop check " +
                    "cannot see every head the daemon runs, so a head still holding its port may go " +
                    "unnoticed and the new daemon can hit EADDRINUSE.",
            )
        }
        output.line("splice: stopping daemon ${running.version} on :$port…")
        // The daemon's own count, heads and gateway routes alike; a read that could not count is no zero.
        val inFlight = (active() as? InflightRead.Count)?.turns
        return daemonStop.stopDaemon(running, key, scope.ports, drainSeconds, inFlight)
    }

    /** DR-174: the stop key, or null having SAID which of the two states it is.
     *
     *  This printed "mgmt-key not found at <path>" for a key sitting at 0000 as well as for one
     *  never minted, because AdminSupport.mgmtKey collapsed both into null. The remedies are
     *  opposites — one chmod versus a re-mint the operator cannot even perform while the daemon
     *  holds the old key in memory — so an operator following the message on the unreadable path
     *  was sent to fix the wrong thing, on a verb whose whole job is to stop a running daemon. */
    private fun stopKeyOrExplain(state: StatePaths): String? {
        val keyFile = state.mgmtKeyFile
        return when (val read = MgmtKeyFile().read(keyFile)) {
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
