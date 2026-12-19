// NEW: the one answer to "which seatd does this machine run". seatd is a daemon a person may have installed on their
// own, so the copy that counts is the one their shell runs, wherever it came from; splice's own store is where to look
// when there is none. Every caller that runs seatd, names its path in a launcher or says whether it is installed asks
// here, so the doctor, the console and the launchers can never disagree. It only reads files.
package splice.storage.install

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.config.InstallPaths
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Finds the seatd under [env]'s PATH, bin folder and splice's own store. */
public class SeatdOnMachine(private val env: EnvReader = EnvReader(System::getenv)) {
    private val paths = InstallPaths(envReader = env)

    /** The [seatd] program and the [pipe] of the same install. [ours] says the copy sits in splice's own store, where
     *  its folder names its [version]; only asking another install tells its version. */
    public data class Found(val seatd: Path, val pipe: Path, val ours: Boolean, val version: String?)

    /** The seatd this machine runs: the first on the PATH or in the bin folder, else splice's own copy, this
     *  release's first and then the newest. A `seatd` with no `seatd-pipe` in its install is another program of that
     *  name (Linux's seat daemon) and is passed. */
    public fun find(): Found? = (onPath() + inStore()).firstNotNullOfOrNull(::read)

    /** The `seatd-pipe` a launcher names. The person's own when they run one, or a newer version already in splice's
     *  store (e.g. after `splice upgrade --rollback`). Otherwise where this release's copy of splice's is, or will be
     *  once it is installed: a launcher laid before the install, or while an older copy is still the one on the PATH,
     *  starts running the new one the moment it lands, without being laid again. */
    public fun launcherPipe(): Path? {
        val found = find()
        val pinnedVersion = paths.seatdBin?.parent?.fileName?.toString()
        val keepFound = found != null && (
            !found.ours ||
                (
                    found.version != null && pinnedVersion != null &&
                        SEMVER_VERSION.matches(found.version) && SEMVER_VERSION.matches(pinnedVersion) &&
                        order(found.version) > order(pinnedVersion)
                    )
            )
        return if (keepFound) found.pipe else paths.desktopPipe
    }

    /** A relative PATH entry means another folder to each program that reads it, and is passed. Canonical user and OS
     *  bin folders follow PATH so daemons under systemd/launchd minimal PATH resolve the same seatd as a login shell.
     *  System folders (/opt/homebrew/bin, /usr/local/bin) are scanned only when SPLICE_SYSTEM_ROOT is set or PATH
     *  includes /usr/bin outside temp sandboxes (a real OS environment rather than a sandboxed test PATH). */
    private fun onPath(): List<Path> = (
        env("PATH").orEmpty().split(File.pathSeparator)
            .filter(String::isNotBlank)
            .mapNotNull(::folder)
            .filter(Path::isAbsolute) +
            listOf(paths.binDir) +
            canonicalBinDirs()
        ).distinct()
        .map { it.resolve(SEATD) }

    private fun canonicalBinDirs(): List<Path> {
        val home = UserHome.dir(env)
        val userDirs = listOf(
            home.resolve(".local/bin"),
            home.resolve(".bun/bin"),
            home.resolve(".cargo/bin"),
        )
        val explicitRoot = env(SEATD_SYSTEM_ROOT_ENV)?.takeIf(String::isNotBlank)?.let(::folder)
        val systemDirs = when {
            explicitRoot != null -> listOf(
                explicitRoot.resolve("opt/homebrew/bin"),
                explicitRoot.resolve("usr/local/bin"),
            )
            probesRealSystemDirs(home) -> listOf(Path.of("/opt/homebrew/bin"), Path.of("/usr/local/bin"))
            else -> emptyList()
        }
        return userDirs + systemDirs
    }

    /** Probes host `/opt/homebrew/bin` and `/usr/local/bin` only in real OS environments (PATH includes `/usr/bin`
     *  and home/share are not sandboxed under temp directories), keeping synthetic unit tests hermetic. */
    private fun probesRealSystemDirs(home: Path): Boolean {
        val pathEntries = env("PATH").orEmpty().split(File.pathSeparator)
        if ("/usr/bin" !in pathEntries) return false
        return !underTemp(home) && !underTemp(paths.shareDir)
    }

    private fun underTemp(path: Path): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        val tmpProp = System.getProperty("java.io.tmpdir")?.takeIf(String::isNotBlank)?.let(::folder)
        val roots = buildList {
            add(Path.of("/tmp"))
            tmpProp?.let { add(it) }
            if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
                add(Path.of("/private/tmp"))
                add(Path.of("/var/folders"))
            }
        }
        return roots.any { root ->
            normalized.startsWith(root) || real(root)?.let { real(normalized)?.startsWith(it) == true } == true
        }
    }

    /** Splice's store is never followed through a link: what a link points at is not what splice installed. */
    private fun inStore(): List<Path> {
        val root = paths.seatdRoot
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root)) return emptyList()
        val pinned = listOfNotNull(paths.seatdBin?.parent)
        return (pinned + listOf(root) + versions(root)).distinct()
            .flatMap { listOf(it.resolve(SEATD), it.resolve("bin").resolve(SEATD)) }
    }

    /** The store's version folders, newest first, each number of a version compared as a number. */
    private fun versions(root: Path): List<Path> = try {
        Files.list(root).use { all ->
            all.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .toList()
                .sortedByDescending { order(it.fileName.toString()) }
        }
    } catch (failure: IOException) {
        HandledFailures.record("seatd_on_machine.list_store", failure)
        emptyList()
    } catch (failure: UncheckedIOException) {
        HandledFailures.record("seatd_on_machine.list_store_entries", failure)
        emptyList()
    }

    private fun order(version: String): String =
        version.split('.', '-').joinToString(".") { part ->
            part.toLongOrNull()?.let { ORDER_WIDTH.format(it) } ?: part
        }

    /** The pipe beside the program itself comes first: a `seatd-pipe` left in the bin folder by another install is
     *  not this seatd's. */
    private fun read(seatd: Path): Found? {
        val real = seatd.takeIf(::program)?.let(::real)
        val pipe = real?.let { listOf(it.resolveSibling(PIPE), seatd.resolveSibling(PIPE)).firstOrNull(::program) }
        if (real == null || pipe == null) return null
        val store = paths.seatdRoot.takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }?.let(::real)
        val inStore = store?.takeIf(real::startsWith)?.relativize(real)
        return Found(
            seatd = seatd.toAbsolutePath().normalize(),
            pipe = pipe.toAbsolutePath().normalize(),
            ours = inStore != null,
            version = inStore?.takeIf { it.nameCount >= 2 }?.getName(0)?.toString(),
        )
    }

    private fun program(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)

    /** [path] resolved, or null when it is absent. Probes of optional PATH and temp roots routinely name missing
     *  folders, so absence is quiet; any other filesystem failure is still a handled failure. */
    private fun real(path: Path): Path? = when (val resolved = resolve(path)) {
        is Resolution.Found -> resolved.path
        is Resolution.Absent -> null
        is Resolution.Failed -> {
            HandledFailures.record("seatd_on_machine.real_path", resolved.failure)
            null
        }
    }

    private fun resolve(path: Path): Resolution = try {
        Resolution.Found(path.toRealPath())
    } catch (failure: NoSuchFileException) {
        Resolution.Absent(failure)
    } catch (failure: IOException) {
        Resolution.Failed(failure)
    }

    private sealed class Resolution {
        data class Found(val path: Path) : Resolution()

        data class Absent(val failure: NoSuchFileException) : Resolution()

        data class Failed(val failure: IOException) : Resolution()
    }

    private fun folder(entry: String): Path? = try {
        Path.of(entry)
    } catch (failure: InvalidPathException) {
        HandledFailures.record("seatd_on_machine.path_entry", failure)
        null
    }
}

private const val SEATD = "seatd"
private const val PIPE = "seatd-pipe"
private const val SEATD_SYSTEM_ROOT_ENV = "SPLICE_SYSTEM_ROOT"
private val SEMVER_VERSION = Regex("""[0-9]+(?:\.[0-9]+){2}(?:[-+][0-9A-Za-z.+-]+)?""")

// Wide enough for any number a version holds, so text order is number order.
private const val ORDER_WIDTH = "%019d"
