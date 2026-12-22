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

/** Adds independently verified catalogs, keeping their source row for conflicts and cache writes. */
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
        val loaded = mods.jars.mapNotNull { mod ->
            if (mod.path != null && directory.root.isFailure) null else readJar(mod, findings)
        }
        directory.root.exceptionOrNull()?.let { failure ->
            val reason = (failure as? ModFileFailure)?.reason ?: "directory cannot be read"
            findings += TopologyFinding("mods.dir", reason, mods.dirLine)
        }
        val names = ModeClaimsAcrossJars(builtIn)
        loaded.forEach { jar ->
            jar.catalog.findings.mapTo(findings) { jar.mod.finding(it) }
            findings += names.add(jar)
        }
        val catalogs = listOf(builtIn) + loaded.map { it.catalog }
        val catalog = ModeCatalog(catalogs.flatMap { it.modes }.sortedBy { it.name }, builtIn.findings, names.listed())
        return LoadedMods(catalog, findings, loaded)
    }

    private fun readJar(mod: ModJar, findings: MutableList<TopologyFinding>): LoadedMod? {
        val field = if (mod.path == null) "url" else "path"
        val artifact = Cancellables.runCatchingBestEffort { artifacts.acquire(mod, directory) }.getOrElse { failure ->
            findings += when (failure) {
                is ModFileFailure -> mod.finding(failure.reason, failure.field.ifEmpty { field })
                is NoSuchFileException -> mod.finding("JAR file does not exist", field)
                else -> mod.finding("could not read mod source", field)
            }
            return null
        }
        val loader = Cancellables.runCatchingBestEffort {
            ModJarClassLoader(parent, artifact.bytes)
        }.getOrElse { failure ->
            val reason = (failure as? ModFileFailure)?.reason ?: "archive is not a valid JAR"
            findings += mod.finding(reason, field)
            return null
        }
        val catalog = loader.catalog()
        if (catalog.listed.isEmpty()) findings += mod.finding("archive has no modes in splice-modes/index")
        return LoadedMod(mod, artifact.path, artifact.takeIf { it.downloaded }, catalog)
    }
}

/** Shared mode/tool namespaces span shipped and external catalogs even though class loaders are isolated. */
internal class ModeClaimsAcrossJars(builtIn: ModeCatalog) {
    private val names = builtIn.listed.toMutableSet()
    private val servers = builtIn.modes.map { it.manifest.server }.toMutableSet()
    private val tools = builtIn.modes.flatMap(::toolsOf).toMutableSet()

    public fun listed(): List<String> = names.sorted()

    public fun add(jar: LoadedMod): List<TopologyFinding> = buildList {
        jar.catalog.listed.filterNot(names::add).forEach { name ->
            add(jar.mod.finding("mode name '$name' is already provided by a built-in mode or another mod"))
        }
        jar.catalog.modes.forEach { mode ->
            if (!servers.add(mode.manifest.server)) {
                val server = mode.manifest.server
                add(jar.mod.finding("mode '${mode.name}' uses an already claimed server name '$server'"))
            }
            toolsOf(mode).filterNot(tools::add).forEach { tool ->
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
) {
    public val externalNames: Set<String> = jars.flatMap { it.catalog.modes }.mapTo(LinkedHashSet()) { it.name }
    public val pinnedPaths: Set<Path> = jars.mapTo(mutableSetOf()) { it.path }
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
