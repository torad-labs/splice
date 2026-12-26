// NEW: Oct 12, 2026 — the one public entry of the cold start, shared by `splice dashboard` and `splice restart`.
// Split from DaemonLaunch, which keeps the argv and the ensureDaemon composer it delegates to.
package splice.lifecycle.start

import splice.core.GATEWAY_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonHealth
import splice.storage.config.RunningJar
import java.nio.file.Path

/** Only a standalone daemon may be stopped by the CLI. */
internal sealed class RestartRoute {
    data class Refused(val reason: String) : RestartRoute()
    sealed class Selected : RestartRoute() {
        abstract val start: ColdStartRoute
    }

    data class Managed(override val start: ColdStartRoute.Unit) : Selected()
    data class Standalone(override val start: ColdStartRoute) : Selected()
}

/** The daemon cold start `splice dashboard` and `splice restart` share: the supervisor unit when this
 *  box has one, the raw spawn otherwise, then the wait for the expected version. [errors] carries the
 *  corrupt-TOML diagnostic the supervisor-unit read can raise; stdout belongs to the verb. [supervised]
 *  and [startupPolls] keep their defaults outside this module's tests. */
public class DaemonColdStart(
    output: TerminalOutput,
    errors: TerminalOutput,
    env: EnvReader,
    jar: RunningJar,
    private val supervised: SupervisedStart = HostSupervisedStart.of(env, errors),
    startupPolls: Int = STARTUP_POLLS,
    unitWaitSeconds: Long? = null,
) {

    private val launch = DaemonHealth().let { health ->
        val spawn = DaemonSpawn(output, health, jar, env)
        DaemonLaunch(output, health, spawn, supervised, startupPolls, unitWaitSeconds)
    }

    /** Cold-start the daemon detached (survives this CLI exiting) and wait until it answers with
     *  [expectedVersion] (this CLI's own, or the one an upgrade just activated). */
    public fun ensureDaemon(port: Int, expectedVersion: String = GATEWAY_VERSION): Boolean =
        launch.ensureDaemon(port, expectedVersion)

    internal fun restartRoute(port: Int, target: LaunchTarget? = null, wrapper: Boolean = false): RestartRoute =
        launch.restartRoute(port, supervised.route(port = port, stateDir = target?.stateDir, wrapper = wrapper))

    /** Return no start handle: a service located from an unreadable file can only be contacted. */
    internal fun existingRefusal(target: LaunchTarget, config: Path): String? {
        val route = supervised.route(
            port = target.controlPort,
            stateDir = target.stateDir,
            wrapper = true,
            existingOnly = config,
        )
        return (launch.restartRoute(target.controlPort, route) as? RestartRoute.Refused)?.reason
    }

    internal fun ensureOn(route: ColdStartRoute, port: Int, expectedVersion: String): Boolean =
        launch.ensureDaemon(port, expectedVersion, route)

    /** The active supervisor on this shell's route, or null for a standalone daemon or a unit at rest. */
    public fun activeUnit(): String? = launch.activeUnit()

    /** The supervisor unit a start of this shell's daemon goes through, running or not, or null when
     *  this shell's daemon is its own (a selector is set) or there is no unit on the box. */
    public fun supervisorUnit(): String? = launch.supervisorUnit()

    /** `splice start`: the exit code once the supervisor unit has the daemon answering on [port], as every
     *  cold start does where a unit serves this shell (V4-190), running or not; null where none does, and
     *  the daemon runs in the calling process. A `start` typed while splice.service
     *  restarted took its port, with no heap cap and nothing to restart it. */
    @JvmOverloads
    public fun startThroughUnit(port: Int, stateDir: Path? = null): Int? {
        val route = supervised.route(port = port, stateDir = stateDir)
        if (route is ColdStartRoute.Raw) return null
        return if (ensureOn(route, port, GATEWAY_VERSION)) 0 else 1
    }

    /** V4-395: what a restart says when the supervisor unit runs another home's daemon (or cannot be shown
     *  to run this one's) on [port], or null when the unit is this home's or this shell's daemon is its own.
     *  A restart that gets a sentence stops there: nothing is signalled and no unit verb is run. */
    public fun foreignUnitRefusal(port: Int): String? = (restartRoute(port) as? RestartRoute.Refused)?.reason

    /** V4-243: restart [unit] through systemd and wait until the daemon answers with [expectedVersion]. */
    internal fun restartUnit(
        unit: String,
        port: Int,
        expectedVersion: String,
        beforeWhole: BeforeWholeRestart,
    ): Boolean = launch.restartUnit(unit, port, expectedVersion, beforeWhole = beforeWhole)
}
