package splice.app.modes

import splice.app.control.engine.ControlRouteClaims
import splice.app.desktop.DesktopRosterRefresh
import splice.app.mods.install.GlobalModFiles
import splice.app.mods.install.ModFolderPolicy
import splice.app.mods.sessions.InstalledModNames
import splice.core.topology.mods.ModJar
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCatalog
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
internal class FolderModes(
    private val paths: StatePaths,
    private val parent: ClassLoader,
    private val fixed: ModeCatalog,
    private val claims: ControlRouteClaims,
    private val pinned: Set<Path>,
    private val policy: ModFolderPolicy = GlobalModFiles(paths),
) {
    private val directory = policy.root
    private val active = mutableMapOf<Path, LoadedMod>()
    private val inspected = mutableMapOf<Path, Stamp>()
    private val failures = mutableSetOf<Path>()
    private val reader = ModArtifacts(paths.stateDir)

    @Volatile var catalog: ModeCatalog = fixed
        private set

    fun discovered(mode: FoundMode): Boolean = fixed.mode(mode.name) == null

    suspend fun watch(log: LogSink, reserved: InstalledModNames, publish: DesktopRosterRefresh) {
        val waiter = ProcessWaiter()
        while (true) {
            waiter.wait(RESCAN_MS)
            val changed = refresh(reserved)
            report(log)
            if (changed) publish.refresh()
        }
    }

    fun report(log: LogSink) {
        failures.forEach { path ->
            log("[modes] rejected ${LogSafe.str(path.fileName.toString())}: invalid, unsafe or conflicting archive\n")
        }
        failures.clear()
    }

    fun refresh(reserved: InstalledModNames? = null): Boolean {
        val files = Cancellables.runCatchingBestEffort { entries() }.getOrElse {
            reject(directory, it)
            return false
        }
        val before = catalog
        inspected.keys.retainAll(files)
        if (active.keys.retainAll(files)) catalog = merge(active.values)
        for (path in files) {
            Cancellables.runCatchingBestEffort { inspect(path, reserved) }.onFailure { reject(path, it) }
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

    private fun inspect(path: Path, reserved: InstalledModNames?) {
        val attrs = Files.readAttributes(path, "posix:fileKey,size,lastModifiedTime,permissions,owner", NOFOLLOW_LINKS)
        val stamp = Stamp(
            attrs["fileKey"]?.toString(),
            attrs["size"] as Long,
            attrs["lastModifiedTime"] as FileTime,
            attrs["permissions"].toString(),
            attrs["owner"].toString(),
        )
        if (inspected.put(path, stamp) == stamp) return
        require(policy.safe(path))
        val bytes = reader.read(path)
        val pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        if (active[path]?.mod?.sha256 == pin) return
        val source = ModJar(path.fileName.toString(), path.toString(), null, pin, 0, emptyMap())
        val read = ModJarClassLoader(parent, bytes).catalog()
        require(read.findings.isEmpty() && read.modes.isNotEmpty())
        val candidate = LoadedMod(source, path, null, read)
        val others = active.filterKeys { it != path }
        val names = ModeClaimsAcrossJars(merge(others.values))
        require(names.add(candidate).isEmpty())
        val taken = reserved?.names().orEmpty()
        require(read.modes.none { it.manifest.server in taken })
        val next = merge(others.values + candidate)
        require(claims.of(next, paths).isEmpty())
        active[path] = candidate
        catalog = next
    }

    private fun merge(jars: Collection<LoadedMod>): ModeCatalog {
        val modes = fixed.modes + jars.flatMap { it.catalog.modes }
        return ModeCatalog(modes.sortedBy { it.name }, fixed.findings, modes.map { it.name }.sorted())
    }

    private fun reject(path: Path, failure: Throwable) {
        HandledFailures.record("modes.folder.read", failure)
        failures.add(path)
    }

    private data class Stamp(
        val key: String?,
        val size: Long,
        val modified: FileTime,
        val permissions: String,
        val owner: String,
    )
}
