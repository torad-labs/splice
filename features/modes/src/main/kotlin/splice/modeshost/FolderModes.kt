package splice.modeshost

import splice.core.model.DesktopRosterRefresh
import splice.core.topology.mods.ModJar
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCatalog
import splice.mods.install.GlobalModFiles
import splice.mods.install.ModFolderPolicy
import splice.mods.sessions.InstalledModNames
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat

// why: coalesce editor saves, including moves into a folder that did not exist at boot.
private const val RESCAN_MS = 2_000L

/** Single writer, immutable publications. A broken neighbor cannot prevent an independent upgrade.
 *  Only the operator's directory, or a project folder the operator trusts in Claude Code, runs in process. */
public class FolderModes(
    private val paths: StatePaths,
    private val parent: ClassLoader,
    private val fixed: ModeCatalog,
    private val claims: RouteClaimsCheck,
    private val pinned: Set<Path>,
    private val policy: ModFolderPolicy = GlobalModFiles(paths),
) {
    private val directory = policy.root
    private val active = mutableMapOf<Path, LoadedMod>()
    private val inspected = mutableMapOf<Path, Stamp>()

    // What each archive that was well formed but clashed with another was judged against.
    private val clashed = mutableMapOf<Path, Beside>()
    private val failures = mutableSetOf<Path>()
    private val reader = ModArtifacts(paths.stateDir)

    @Volatile public var catalog: ModeCatalog = fixed
        private set

    // The archive each mode of [catalog] that this folder added was loaded from, published with it.
    @Volatile private var sources: Map<String, Path> = emptyMap()

    public fun discovered(mode: FoundMode): Boolean = fixed.mode(mode.name) == null

    /** The archive of this folder [mode] was loaded from, or null when the folder did not add it. */
    public fun source(mode: FoundMode): Path? = sources[mode.name]

    public suspend fun watch(log: LogSink, reserved: InstalledModNames, publish: DesktopRosterRefresh) {
        val waiter = ProcessWaiter()
        while (true) {
            waiter.wait(RESCAN_MS)
            val changed = refresh(reserved)
            report(log)
            if (changed) publish.refresh()
        }
    }

    public fun report(log: LogSink) {
        failures.forEach { path ->
            log("[modes] rejected ${LogSafe.str(path.fileName.toString())}: invalid, unsafe or conflicting archive\n")
        }
        failures.clear()
    }

    public fun refresh(reserved: InstalledModNames? = null): Boolean {
        val files = Cancellables.runCatchingBestEffort { entries() }.getOrElse {
            reject(directory, it)
            return false
        }
        val before = catalog
        val taken = reserved?.names().orEmpty()
        inspected.keys.retainAll(files)
        clashed.keys.retainAll(files)
        if (active.keys.retainAll(files)) publish(merge(active.values))
        for (path in files) {
            Cancellables.runCatchingBestEffort { inspect(path, taken) }.onFailure { reject(path, it) }
        }
        return before !== catalog
    }

    private fun entries(): List<Path> {
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return emptyList()
        require(policy.available())
        // Pins have already been resolved. Compare in the same namespace even when HOME has
        // an aliased ancestor (for example /var -> /private/var on macOS).
        val canonical = directory.toRealPath()
        return Files.newDirectoryStream(directory, "*.jar").use { files ->
            files.filterNot { it.fileName.toString().startsWith(".") || canonical.resolve(it.fileName) in pinned }
                .sorted()
        }
    }

    private fun inspect(path: Path, taken: Set<String>) {
        val attrs = Files.readAttributes(path, "posix:fileKey,size,lastModifiedTime,permissions,owner", NOFOLLOW_LINKS)
        val stamp = Stamp(
            attrs["fileKey"]?.toString(),
            attrs["size"] as Long,
            attrs["lastModifiedTime"] as FileTime,
            attrs["permissions"].toString(),
            attrs["owner"].toString(),
        )
        // An unchanged archive is read again only when what it clashed with has changed.
        val beside = Beside(catalog, taken)
        val judged = clashed[path] ?: beside
        if (inspected.put(path, stamp) == stamp && judged == beside) return
        clashed.remove(path)
        require(policy.safe(path))
        val bytes = reader.read(path)
        val pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (active[path]?.mod?.sha256 == pin) return
        val source = ModJar(path.fileName.toString(), path.toString(), null, pin, 0, emptyMap())
        val read = ModJarClassLoader(parent, bytes).catalog()
        require(read.findings.isEmpty() && read.modes.isNotEmpty())
        val candidate = LoadedMod(source, path, null, read)
        clashed[path] = beside
        val others = active.filterKeys { it != path }
        val names = ModeClaimsAcrossJars(merge(others.values))
        require(names.add(candidate).isEmpty())
        require(read.modes.none { it.manifest.server in taken })
        val next = merge(others.values + candidate)
        require(claims.of(next, paths).isEmpty())
        clashed.remove(path)
        active[path] = candidate
        publish(next)
    }

    private fun publish(next: ModeCatalog) {
        sources = active.flatMap { (path, jar) -> jar.catalog.modes.map { it.name to path } }.toMap()
        catalog = next
    }

    private fun merge(jars: Collection<LoadedMod>): ModeCatalog {
        val modes = fixed.modes + jars.flatMap { it.catalog.modes }
        val listed = fixed.listed + modes.map { it.name }
        return ModeCatalog(modes.sortedBy { it.name }, fixed.findings, listed.distinct().sorted())
    }

    private fun reject(path: Path, failure: Throwable) {
        HandledFailures.record("modes.folder.read", failure)
        failures.add(path)
    }

    /** The other modes and the installed names a candidate must not repeat. */
    private data class Beside(val catalog: ModeCatalog, val taken: Set<String>)

    private data class Stamp(
        val key: String?,
        val size: Long,
        val modified: FileTime,
        val permissions: String,
        val owner: String,
    )
}
