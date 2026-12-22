// Boot and preflight share the built-in, pinned and folder catalogs. Only the daemon continues watching.
package splice.modeshost

import splice.core.mode.FoundModes
import splice.core.topology.TopologyFinding
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeCatalogReader
import splice.mods.ModProjects
import splice.mods.install.InstalledMods
import splice.storage.config.StatePaths
import splice.topology.BootSettings
import splice.topology.RetiredSettings
import splice.topology.TopologyStatePaths

/** Builds the route-claims check from the environment once wired by the host. */
public fun interface RouteClaimsFactory {
    public operator fun invoke(env: EnvReader): RouteClaimsCheck
}

/** The catalog of the jar [loader] reads, and what boot is handed of it. */
public class ModeBoot(
    private val loader: ClassLoader = ClassLoader.getSystemClassLoader(),
    private val claimsFactory: RouteClaimsFactory,
) {
    private val builtIn = ModeCatalogReader(loader).read()
    private var external: LoadedMods? = null
    public var folder: FolderModes? = null
        private set
    public val fixed: ModeCatalog get() = external?.catalog ?: builtIn
    public val catalog: ModeCatalog get() = folder?.catalog ?: fixed
    public val externalNames: Set<String> get() = external?.externalNames.orEmpty()

    public fun beside(env: EnvReader): BootSettings {
        val paths = TopologyStatePaths(env)
        return BootSettings(RetiredSettings(env)) { mods, configDir, topology, discover ->
            val statePaths = paths.of(topology)
            external = if (mods.dir != null || mods.jars.isNotEmpty()) {
                ExternalModes(loader, builtIn, mods, configDir, statePaths.stateDir).read()
            } else {
                null
            }
            val claims = claimsFactory(env)
            val pins = external
            folder = if (discover && pins?.findings.isNullOrEmpty()) {
                FolderModes(statePaths, loader, fixed, claims, pins?.pinnedPaths.orEmpty()).also {
                    it.refresh(InstalledMods(statePaths))
                }
            } else {
                null // Don't execute an archive whose explicit pin failed, even during config preflight.
            }
            found(claims.of(fixed, statePaths))
        }
    }

    /** Project archives load after boot but must respect the same control-plane reservations. */
    internal fun projectModes(paths: StatePaths, projects: ModProjects, log: LogSink): ProjectModes =
        ProjectModes(paths, loader, projects, log, claimsFactory(paths.envReader))

    /** Called only for daemon boot after a clean read and after its state directory is secured. Returns a log line for
     *  each download that could not be saved. */
    public fun persist(): List<String> = external?.persist().orEmpty()

    public fun log(log: LogSink) {
        external?.log(log)
        folder?.report(log)
    }

    /** The names of the modes found, every one the index lists (a broken one too, so a table naming it is not also
     *  told it names no mode), and each catalog finding, named by its mode. */
    private fun found(claims: List<TopologyFinding>): FoundModes {
        val findings = builtIn.findings.map { said ->
            val mode = said.substringBefore(':').removePrefix("mode ").trim()
            TopologyFinding("mode $mode", said.substringAfter(':').trim(), origin = TopologyFinding.Origin.Mode(mode))
        }
        return FoundModes(catalog.listed.toSet(), findings + external?.findings.orEmpty() + claims)
    }
}
