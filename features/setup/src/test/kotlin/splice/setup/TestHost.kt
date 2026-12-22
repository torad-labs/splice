// The machine :app hands the setup commands, for a test that passes its own part of it: it prints where the terminal
// does, and nothing on it starts a daemon, adds a provider or lays a unit.
package splice.setup

import splice.auth.OAuthLoginSpecs
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.ExecutableJar
import splice.lifecycle.hub.HubUnits
import splice.onboarding.AddPrompter
import splice.onboarding.DaemonRestart
import splice.storage.config.RunningJar
import splice.topology.TopologyLoader

internal object TestHost {
    val out = TerminalOutput(::println)
    val err = TerminalOutput(System.err::println)
    val daemon = DaemonUp { false }
    val jar = RunningJar(ExecutableJar("splice/setup/SetupHost.class", out, err)::path)

    private val steps = object : HostSteps {
        override suspend fun add(name: String, arguments: List<String>): Boolean = error("this test adds $name")
        override fun checkup(env: EnvReader) = Unit

        override fun init(env: EnvReader, output: TerminalOutput) {
            val _ = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath(env))
        }

        override fun hubUnits(env: EnvReader): HubUnits? = null
    }

    val host = SetupHost(
        out,
        err,
        daemon,
        DaemonRestart { false },
        steps,
        OAuthLoginSpecs { _, _, _, _, _ -> error("this test signs in") },
        AddPrompter { _, default -> default },
    )
}
