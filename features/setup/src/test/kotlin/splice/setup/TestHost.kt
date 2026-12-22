// The machine :app hands the setup commands, for a test that passes its own part of it: it prints where the terminal
// does, and nothing on it starts a daemon, adds a provider or lays a unit.
package splice.setup

import splice.auth.OAuthLoginSpecs
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.daemonclient.ExecutableJar
import splice.lifecycle.hub.HubUnits
import splice.onboarding.AddPrompter
import splice.storage.config.RunningJar
import splice.topology.TopologyLoader

internal object TestHost {
    val out = TerminalOutput(::println)

    // Read at each line, so a test that catches System.err catches this.
    val err = TerminalOutput { System.err.println(it) }

    /** This process's environment without the test home's config folder, so splice.toml and keys.toml are read where a
     *  person keeps them, under the home a test makes ([splice.core.config.UserHome.within]). */
    val env =
        EnvReader { name -> System.getenv(name).takeUnless { name == "XDG_CONFIG_HOME" || name == "SPLICE_CONFIG" } }
    val daemon = DaemonUp { false }
    val jar = RunningJar(ExecutableJar("splice/setup/TestHost.class", out, err)::path)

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
