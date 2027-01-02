package splice.app.control

import splice.accounts.status.CommandLoginCatalog
import splice.app.AddWiring
import splice.app.DoctorWiring
import splice.app.LifecycleWiring
import splice.app.console.DrainingRestartAdapter
import splice.app.daemon.BootedTopology
import splice.app.provider.ProviderLoginSpecs
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleLoginFlow
import splice.auth.LoginSessions
import splice.core.model.HeadDiscoveredModels
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.diagnostics.doctor.DoctorReport
import splice.lifecycle.upgrade.AutoUpdateSettings
import splice.lifecycle.upgrade.ConsoleUpgradeStatus
import splice.lifecycle.upgrade.UpgradeChecks
import splice.lifecycle.upgrade.UpgradeStatus
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import splice.topology.TopologyWriter
import java.nio.file.Path

/** The operator-facing services over the booted file. A fileless boot cannot edit topology. */
internal class ConsolePortsWiring(
    private val topology: BootedTopology,
    private val discovered: HeadDiscoveredModels,
    private val configBackups: Path,
    private val log: LogSink,
    catalog: CommandLoginCatalog?,
) {
    private val loginFlow = ConsoleLoginFlow(ProviderLoginSpecs(), catalog)

    fun accounts() = ConsoleAccountsImpl(
        LoginSessions(log = log, flow = loginFlow),
        topologies = splice.auth.ConsoleAccountsTopology {
            topology.snapshot?.read() ?: splice.core.topology.Topology()
        },
    )

    fun keys() = KeyStore(KeyStorePath.defaultPath())

    fun setup(
        keyRotation: KeyRotation,
        handOver: HandOver?,
        routes: GatewayRoutes?,
        successor: splice.lifecycle.restart.DaemonSuccessor,
        playground: splice.diagnostics.playground.PlaygroundProbe,
    ): SetupPortsWiring {
        val checks = UpgradeChecks(
            EnvReader(System::getenv),
            settings = topology.snapshot?.let { LifecycleWiring.updateSettings(it, log) }
                ?: AutoUpdateSettings { null },
        )
        val status = ConsoleUpgradeStatus(EnvReader(System::getenv), checks)
        val runs = LifecycleWiring.consoleUpgrades()
        val writer = topology.snapshot?.let {
            TopologyWriter(it.path, configBackups, it, discovered = discovered)
        }
        topology.snapshot?.let { LifecycleWiring.autoUpdate(runs, it, log).start() }
        return SetupPortsWiring(
            doctor = DoctorReport(DoctorWiring::consoleJson),
            doctorFixes = DoctorWiring.fixes(),
            add = AddWiring.console(log, loginFlow),
            topology = writer,
            wrapperBin = null,
            playground = playground,
            lifecycle = LifecyclePortsWiring(
                UpgradeStatus(status::json),
                checks,
                runs,
                DrainingRestartAdapter(),
                keyRotation,
                handOver,
                routes,
                successor,
            ),
        )
    }
}
