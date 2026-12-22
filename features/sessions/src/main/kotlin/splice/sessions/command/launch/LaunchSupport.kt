// NEW: default dependency wiring for `splice launch claude`.
package splice.sessions.command.launch

import splice.accounts.command.AvailabilitySource
import splice.accounts.command.DaemonAvailabilitySource
import splice.accounts.command.NoAvailability
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.sessions.command.seat.ControlPlanePeerBridge
import splice.sessions.command.seat.DefaultSeatdLocator
import splice.sessions.command.seat.ProcessSeatdRunner
import splice.sessions.command.seat.SeatdCli
import splice.sessions.command.seat.SessionPeerBridge
import java.nio.file.Path

internal data class LaunchDependencies(
    val seatd: SeatdCli,
    val peers: SessionPeerBridge,
    val profiles: LaunchProfileLookup,
    val names: SeatNameGenerator,
    val shims: ShimLocator,
    val runtime: LaunchRuntime,
    val availability: AvailabilitySource = NoAvailability,
)

internal object DefaultLaunchDependencies {
    fun create(env: EnvReader, errors: TerminalOutput): LaunchDependencies {
        val runner = ProcessSeatdRunner()
        return LaunchDependencies(
            seatd = SeatdCli(DefaultSeatdLocator(env), runner),
            peers = ControlPlanePeerBridge(env, errors),
            profiles = TopologyLaunchProfileLookup(env),
            names = DefaultSeatNameGenerator(),
            shims = DefaultShimLocator(env),
            runtime = LaunchRuntime(
                directRunner = runner,
                defaultWorkDir = Path.of("").toAbsolutePath().normalize(),
                caller = EnvCallerIdentity(env),
                pause = ThreadPeerWaitPause(),
            ),
            availability = DaemonAvailabilitySource(env, errors),
        )
    }
}
