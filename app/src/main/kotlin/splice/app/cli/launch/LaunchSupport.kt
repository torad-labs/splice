// NEW: default dependency wiring for `splice launch claude`.
package splice.app.cli.launch

import splice.app.cli.accounts.AvailabilitySource
import splice.app.cli.accounts.DaemonAvailabilitySource
import splice.app.cli.accounts.NoAvailability
import splice.app.cli.session.ControlPlanePeerBridge
import splice.app.cli.session.DefaultSeatdLocator
import splice.app.cli.session.ProcessSeatdRunner
import splice.app.cli.session.SeatdCli
import splice.app.cli.session.SessionPeerBridge
import splice.core.util.EnvReader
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
    fun create(env: EnvReader = EnvReader(System::getenv)): LaunchDependencies {
        val runner = ProcessSeatdRunner()
        return LaunchDependencies(
            seatd = SeatdCli(DefaultSeatdLocator(env), runner),
            peers = ControlPlanePeerBridge(env),
            profiles = TopologyLaunchProfileLookup(env),
            names = DefaultSeatNameGenerator(),
            shims = DefaultShimLocator(env),
            runtime = LaunchRuntime(
                directRunner = runner,
                defaultWorkDir = Path.of("").toAbsolutePath().normalize(),
                caller = EnvCallerIdentity(env),
                pause = ThreadPeerWaitPause(),
            ),
            availability = DaemonAvailabilitySource(env),
        )
    }
}
