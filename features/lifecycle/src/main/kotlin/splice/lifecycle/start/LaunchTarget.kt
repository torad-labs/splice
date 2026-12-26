package splice.lifecycle.start

import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** Locations, never authority to stop a listener. Both are derived from the same selected topology. */
@ConsistentCopyVisibility
public data class LaunchTarget internal constructor(internal val state: StatePaths, public val controlPort: Int) {
    public val stateDir: Path = state.stateDir.toAbsolutePath()
}

public class LaunchTargets(private val env: EnvReader) {
    /** The one selection of the configuration file for [env]: whoever compares or reads it asks here. */
    internal val configFile: Path get() = TopologyLoader.configPath(env)

    /** Diagnostics must neither install a starter nor redirect a failed read to another daemon. */
    public fun read(): LaunchTarget = of(TopologyLoader.readIfPresent(configFile))

    internal fun of(topology: Topology?): LaunchTarget {
        val paths = TopologyStatePaths(env)
        val state = paths.of(topology)
        return LaunchTarget(state, paths.controlPort(topology, state))
    }
}
