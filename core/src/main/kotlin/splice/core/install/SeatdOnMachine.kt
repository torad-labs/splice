// NEW: the one answer to "which seatd does this machine run". seatd is a daemon a person may have installed on their
// own, so the copy that counts is the one their shell runs, wherever it came from; splice's own store is where to look
// when there is none. Every caller that runs seatd, names its path in a launcher or says whether it is installed asks
// here, so the doctor, the console and the launchers can never disagree. It only reads files.
package splice.core.install

import splice.core.config.InstallPaths
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

/** Finds the seatd under [env]'s PATH, bin folder and splice's own store. */
public class SeatdOnMachine(private val env: EnvReader = EnvReader(System::getenv)) {
    private val paths = InstallPaths(envReader = env)

    /** The [seatd] program and the [pipe] beside it. [ours] says the copy sits in splice's own store, where its folder
     *  names its [version]; only asking another install tells its version. */
    public data class Found(val seatd: Path, val pipe: Path, val ours: Boolean, val version: String?)

    /** The seatd this machine runs: the first on the PATH or in the bin folder, else splice's own copy, newest first.
     *  A `seatd` with no `seatd-pipe` beside it is another program of that name (Linux's seat daemon) and is passed. */
    public fun find(): Found? = (onPath() + inStore()).firstNotNullOfOrNull(::read)

    /** The `seatd-pipe` a launcher runs: the found one, else where splice's own copy lands once it is installed, so a
     *  launcher laid before the install starts using it without being laid again. */
    public fun launcherPipe(): Path? = find()?.pipe ?: paths.desktopPipe

    private fun onPath(): List<Path> = env("PATH").orEmpty().split(File.pathSeparator)
        .filter(String::isNotBlank)
        .mapNotNull(::folder)
        .plus(listOf(paths.binDir))
        .map { it.resolve(SEATD) }

    /** Splice's store is never followed through a link: what a link points at is not what splice installed. */
    private fun inStore(): List<Path> {
        val root = paths.seatdRoot
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root)) return emptyList()
        val pinned = listOfNotNull(paths.seatdBin?.parent)
        return (pinned + listOf(root) + versions(root)).distinct()
            .flatMap { listOf(it.resolve(SEATD), it.resolve("bin").resolve(SEATD)) }
    }

    private fun versions(root: Path): List<Path> = try {
        Files.list(root).use { all ->
            all.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .sorted(compareByDescending<Path> { it.fileName.toString() })
                .toList()
        }
    } catch (failure: IOException) {
        HandledFailures.record("seatd_on_machine.list_store", failure)
        emptyList()
    }

    private fun read(seatd: Path): Found? {
        val real = seatd.takeIf(::program)?.let(::real)
        val pipe = real?.let { listOf(seatd.resolveSibling(PIPE), it.resolveSibling(PIPE)).firstOrNull(::program) }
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

    private fun real(path: Path): Path? = try {
        path.toRealPath()
    } catch (failure: IOException) {
        HandledFailures.record("seatd_on_machine.real_path", failure)
        null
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
