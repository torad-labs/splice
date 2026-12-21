package splice.lifecycle.start

import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** Locations, never authority to stop a listener. Both are derived from the same selected topology. */
public class LaunchTarget internal constructor(paths: TopologyStatePaths, topology: Topology?) {
    internal val state = paths.of(topology)
    public val stateDir: Path = state.stateDir.toAbsolutePath()
    public val controlPort: Int = paths.controlPort(topology, state)
}

public class LaunchTargets(private val env: EnvReader) {
    /** The one selection of the configuration file for [env]: whoever compares or reads it asks here. */
    internal val configFile: Path get() = TopologyLoader.configPath(env)

    /** Diagnostics must neither install a starter nor redirect a failed read to another daemon. */
    public fun read(): LaunchTarget = of(TopologyLoader.readIfPresent(configFile))

    internal fun of(topology: Topology?): LaunchTarget = LaunchTarget(TopologyStatePaths(env), topology)
}
