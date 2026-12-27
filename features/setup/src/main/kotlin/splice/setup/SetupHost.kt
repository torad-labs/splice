// The machine a setup command runs on, as :app hands it over: the terminal it writes to, the daemon's start and
// restart, the steps of other commands the wizard repeats, and how a provider signs in. Each command reads
// everything else from the environment it is given.
package splice.setup

import splice.auth.OAuthLoginSpecs
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.lifecycle.hub.HubUnits
import splice.onboarding.AddPrompter

/** Whether a daemon answers on the control port once this returns, starting one when none does. */
public fun interface DaemonUp {
    public fun ensure(port: Int): Boolean
}

/** What other commands do that the wizard repeats: `splice add`, without the restart and the checkup each add ends on
 *  (it runs both once, after its last), `splice doctor`, and the install's own steps. */
public interface HostSteps {
    /** Adds the profile [name] with the `splice add` [arguments] the person's answers make; false when refused. */
    public suspend fun add(name: String, arguments: List<String>): Boolean

    /** `splice doctor`. */
    public fun checkup(env: EnvReader)

    /** `splice init`: the starter splice.toml and what is laid beside it. */
    public fun init(env: EnvReader, output: TerminalOutput)

    /** The MCP hub's units, or null where the hub is not installed. */
    public fun hubUnits(env: EnvReader): HubUnits?
}

public data class SetupHost(
    internal val out: TerminalOutput,
    internal val err: TerminalOutput,
    internal val daemon: DaemonUp,
    internal val restart: DaemonRestart,
    internal val steps: HostSteps,
    internal val signIns: OAuthLoginSpecs,
    internal val prompt: AddPrompter,
) {
    public val recovery: DaemonRecovery get() = DaemonRecovery(daemon, restart)
}
