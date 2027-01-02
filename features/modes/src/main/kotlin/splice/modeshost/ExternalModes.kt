package splice.modeshost

import splice.core.topology.TopologyFinding
import splice.core.topology.mods.ModJar
import splice.core.topology.mods.ModsConfig
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCatalog
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Adds independently verified catalogs, keeping their source row for conflicts and cache writes. An archive with any
 *  finding is not loaded and holds no name, so the mods beside it run (0.8.0). */
internal class ExternalModes(
    private val parent: ClassLoader,
    private val builtIn: ModeCatalog,
    private val mods: ModsConfig,
    private val configDir: Path,
    private val stateDir: Path,
) {
    private val directory = ModDirectory(mods, configDir)
    private val artifacts = ModArtifacts(stateDir)

    public fun read(): LoadedMods {
        val findings = mutableListOf<TopologyFinding>()
        directory.root.exceptionOrNull()?.takeIf { mods.dirLine != null }?.let { failure ->
            val reason = (failure as? ModFileFailure)?.reason ?: "directory cannot be read"
            findings += TopologyFinding("mods.dir", reason, mods.dirLine)
        }
        val claims = ModeClaimsAcrossJars(builtIn)
        val loaded = mods.jars.mapNotNull { readJar(it, findings) }.filter { jar ->
            val found = jar.catalog.findings.map { jar.mod.finding(it) }.ifEmpty { claims.add(jar) }
            findings += found
            found.isEmpty()
        }
        val modes = builtIn.modes + loaded.flatMap { it.catalog.modes }
        val catalog = ModeCatalog(modes.sortedBy { it.name }, builtIn.findings, claims.listed())
        return LoadedMods(catalog, findings, loaded, pinned())
    }

    /** Every path a pin names, loaded or not; null when one names no path, so no archive can be told from it. */
    private fun pinned(): Set<Path>? {
        val named = (mods.jars.mapNotNull { it.path } + mods.withheld).map(directory::paths)
        return if (mods.unlocated || null in named) null else named.filterNotNull().flatten().toSet()
    }

    private fun readJar(mod: ModJar, findings: MutableList<TopologyFinding>): LoadedMod? {
        val field = if (mod.path == null) "url" else "path"
        val artifact = Cancellables.runCatchingBestEffort { artifacts.acquire(mod, directory) }.getOrElse { failure ->
            findings += when (failure) {
                is ModFileFailure -> mod.finding(failure.reason, failure.field.ifEmpty { field })
                is NoSuchFileException -> mod.finding("its JAR file does not exist", field)
                else -> mod.finding("its file could not be read", field)
            }
            return null
        }
        val loader = Cancellables.runCatchingBestEffort {
            ModJarClassLoader(parent, artifact.bytes)
        }.getOrElse { failure ->
            val reason = (failure as? ModFileFailure)?.reason ?: "its file is not a valid JAR"
            findings += mod.finding(reason, field)
            return null
        }
        val catalog = loader.catalog()
        if (catalog.listed.isEmpty()) {
            findings += mod.finding("its archive has no modes in splice-modes/index")
            return null
        }
        return LoadedMod(mod, artifact.path, artifact.takeIf { it.downloaded }, catalog)
    }
}

/** Shared mode/tool namespaces span shipped and external catalogs even though class loaders are isolated. */
internal class ModeClaimsAcrossJars(builtIn: ModeCatalog) {
    private val names = builtIn.listed.toMutableSet()
    private val servers = builtIn.modes.map { it.manifest.server }.toMutableSet()
    private val tools = builtIn.modes.flatMap(::toolsOf).toMutableSet()

    public fun listed(): List<String> = names.sorted()

    /** What [jar] clashes over. One that clashes takes no name, so a later mod may. */
    public fun add(jar: LoadedMod): List<TopologyFinding> {
        val clashes = clashes(jar)
        if (clashes.isEmpty()) {
            names += jar.catalog.listed
            servers += jar.catalog.modes.map { it.manifest.server }
            tools += jar.catalog.modes.flatMap(::toolsOf)
        }
        return clashes
    }

    private fun clashes(jar: LoadedMod): List<TopologyFinding> = buildList {
        jar.catalog.listed.filter { it in names }.forEach { name ->
            add(jar.mod.finding("mode name '$name' is already provided by a built-in mode or another mod"))
        }
        jar.catalog.modes.forEach { mode ->
            val server = mode.manifest.server
            if (server in servers) {
                add(jar.mod.finding("mode '${mode.name}' uses an already claimed server name '$server'"))
            }
            toolsOf(mode).filter { it in tools }.forEach { tool ->
                add(jar.mod.finding("mode '${mode.name}' uses an already claimed tool name '$tool'"))
            }
        }
    }

    private fun toolsOf(mode: FoundMode): List<String> = mode.tools.map { it.offeredAs }
}

internal class LoadedMods(
    public val catalog: ModeCatalog,
    public val findings: List<TopologyFinding>,
    jars: List<LoadedMod>,
    /** Where every pinned archive may be, one that did not load included; null when that cannot be told. */
    public val pinnedPaths: Set<Path>?,
) {
    public val externalNames: Set<String> = jars.flatMap { it.catalog.modes }.mapTo(LinkedHashSet()) { it.name }

    /** The archive each pinned mode was loaded from, by the mode's name. */
    public val sources: Map<String, Path> =
        jars.flatMap { jar -> jar.catalog.modes.map { it.name to jar.path } }.toMap()
    private val paths = jars.map { it.path to it.mod.sha256 }
    private val downloads = jars.mapNotNull { mod -> mod.download?.let { mod.mod to it } }.toMutableList()

    /** Saves each download for the next start. The modes already run from the verified bytes in memory, so a save
     *  that fails is a line for the log, never a reason to refuse the boot. */
    public fun persist(): List<String> {
        val unsaved = downloads.distinctBy { it.second.path }.mapNotNull { (mod, artifact) ->
            Cancellables.runCatchingCancellable { artifact.cache() }.exceptionOrNull()?.let { failure ->
                HandledFailures.record("modes.external.persist_cache", failure)
                "mod JAR '${LogSafe.str(mod.name)}' is running, but could not be saved to " +
                    "${LogSafe.str(artifact.path.toString())}; the next start downloads it again"
            }
        }
        downloads.clear()
        return unsaved
    }

    public fun log(log: LogSink) {
        paths.forEach { (path, pin) -> log("loaded mod JAR ${LogSafe.str(path.toString())} (SHA-256 $pin)") }
    }
}

internal data class LoadedMod(
    public val mod: ModJar,
    public val path: Path,
    public val download: PinnedMod?,
    public val catalog: ModeCatalog,
)
