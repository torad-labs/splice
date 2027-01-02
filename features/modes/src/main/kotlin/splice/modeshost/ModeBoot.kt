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
import java.nio.file.Path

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

    /** Every mode that serves whatever the mods folder holds: the shipped and the pinned ones, without one whose
     *  route is taken. */
    public var fixed: ModeCatalog = builtIn
        private set
    public var folder: FolderModes? = null
        private set
    public val catalog: ModeCatalog get() = folder?.catalog ?: fixed
    public val externalNames: Set<String> get() = external?.externalNames.orEmpty()

    /** The archive each `[[mods.jar]]` mode was loaded from, by the mode's name. */
    public val externalSources: Map<String, Path> get() = external?.sources.orEmpty()

    public fun beside(env: EnvReader): BootSettings {
        val paths = TopologyStatePaths(env)
        return BootSettings(RetiredSettings(env)) { mods, configDir, topology ->
            val statePaths = paths.of(topology)
            val read = ExternalModes(loader, builtIn, mods, configDir, statePaths.stateDir).read()
            val claims = claimsFactory(env)
            // A shipped mode keeps its route from a pinned one.
            val shippedFirst = read.catalog.modes.sortedBy { it.name in read.externalNames }
            val taken = claims.of(read.catalog.copy(modes = shippedFirst), statePaths)
            val lost = taken.mapNotNull { (it.origin as? TopologyFinding.Origin.Mode)?.name }.toSet()
            external = read
            fixed = read.catalog.copy(modes = read.catalog.modes.filterNot { it.name in lost })
            // Never run a loose archive that could be one whose pin did not hold.
            folder = read.pinnedPaths?.let { pinned -> FolderModes(statePaths, loader, fixed, claims, pinned) }
            folder?.refresh(InstalledMods(statePaths))
            found(taken)
        }
    }

    /** Project archives load after boot but must respect the same control-plane reservations. */
    internal fun projectModes(paths: StatePaths, projects: ModProjects, log: LogSink): ProjectModes =
        ProjectModes(paths, loader, projects, log, claimsFactory(paths.envReader))

    /** Called only for daemon boot after its read and after its state directory is secured. Returns a log line for
     *  each download that could not be saved. */
    public fun persist(): List<String> = external?.persist().orEmpty()

    public fun log(log: LogSink) {
        external?.log(log)
        folder?.report(log)
        if (folder == null) log("[modes] mods folder not read: a [[mods.jar]] entry does not say which file it pins\n")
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
