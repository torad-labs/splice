// NEW: the machine as the setup commands reach it (features/setup): the terminal, the daemon's start and restart,
// `splice add`, the install's own steps, and each provider's sign-in.
package splice.app

import splice.app.provider.ProviderLoginSpecs
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.lifecycle.hub.HubUnits
import splice.onboarding.AddDoctor
import splice.setup.DaemonUp
import splice.setup.HostSteps
import splice.setup.SetupHost

/** [out] is stdout and [err] stderr. */
internal class SetupWiring(private val out: TerminalOutput, private val err: TerminalOutput) {
    fun host(): SetupHost = SetupHost(
        out,
        err,
        DaemonUp(LifecycleWiring::ensureDaemon),
        DaemonRestart { LifecycleWiring.restart() },
        WizardSteps,
        ProviderLoginSpecs(),
        ConsolePrompter(),
    )
}

/** Each add would restart the daemon and end on `splice doctor`: setup restarts once after its last plan and runs the
 *  checkup once too. Until Nov 11, 2026 a setup that added three plans printed the whole report three times. */
private object WizardSteps : HostSteps {
    override suspend fun add(name: String, arguments: List<String>): Boolean =
        AddWiring.add(restart = DaemonRestart { true }, doctor = AddDoctor { true })
            .add(listOf(name) + arguments, EnvReader(System::getenv))

    override fun checkup(env: EnvReader) {
        val _ = AddWiring.checkup()(env)
    }

    override fun init(env: EnvReader, output: TerminalOutput) = InstallWiring.init(env, output)

    override fun hubUnits(env: EnvReader): HubUnits? = InstallWiring.units(env)
}
