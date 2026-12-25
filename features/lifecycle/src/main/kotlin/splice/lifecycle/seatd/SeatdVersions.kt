package splice.lifecycle.seatd

import splice.core.util.HandledFailures
import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.upgrade.ReleaseOrder
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val SEATD_BINARY = "seatd"
internal const val SEAT_BINARY = "seat"
internal const val SEATD_PIPE_BINARY: String = "seatd-pipe"

internal val seatdBinaryNames = setOf(
    SEATD_BINARY,
    SEAT_BINARY,
    SEATD_PIPE_BINARY,
    "seatd-daemon",
    "seatd-holder",
    "seatd-attach",
    "seatd-send",
    "seatd-web",
    "seatd-workflows",
)

/** Layout and retention for the seatd bundle. Each running launcher keeps the executable it started from. */
internal class SeatdVersions(val root: Path, val platform: SeatdPlatform) {
    fun location(version: String): SeatdInstaller.Location =
        SeatdInstaller.Location(root.resolve(version).resolve(SEATD_BINARY), version)

    fun matches(location: SeatdInstaller.Location, asset: SeatdDownload): Boolean =
        installed(location.path) &&
            Files.isRegularFile(location.path.resolveSibling(asset.receipt), LinkOption.NOFOLLOW_LINKS)

    fun installed(path: Path): Boolean {
        val dir = path.parent ?: return false
        return !Files.isSymbolicLink(root) &&
            Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) &&
            hasExecutableBinary(dir.resolve(SEATD_BINARY)) &&
            hasPipeEntry(dir.resolve(SEATD_PIPE_BINARY))
    }

    fun hasInstallation(): Boolean = try {
        !Files.isSymbolicLink(root) && ReleaseDirectories.children(root).any(::hasAnyInstall)
    } catch (failure: IOException) {
        HandledFailures.record("seatd_versions.has_installation", failure)
        false
    } catch (failure: UncheckedIOException) {
        HandledFailures.record("seatd_versions.has_installation_iter", failure)
        false
    }

    private val rollbackRoot: Path get() = root.resolve(".rollback")

    fun newRollback(version: String): Path {
        Files.createDirectories(rollbackRoot)
        if (Files.isSymbolicLink(rollbackRoot)) throw IOException("Cannot save seatd rollback in $rollbackRoot")
        return Files.createTempDirectory(rollbackRoot, "$version-")
    }

    /** Removes unused older copies. Every removal is tried, and the ones that stay are named in the notice. */
    fun prune(current: SeatdInstaller.Location, rollback: Path?): String? {
        val left = Unpruned()
        try {
            val stale = if (Files.isDirectory(rollbackRoot, LinkOption.NOFOLLOW_LINKS)) {
                ReleaseDirectories.children(rollbackRoot).filterNot { it == rollback }
            } else {
                emptyList()
            }
            discardOld(current, left)
            discardUnused(stale, left)
        } catch (failure: IOException) {
            HandledFailures.record("seatd_versions.prune", failure)
            left.unchecked = true
        } catch (failure: UncheckedIOException) {
            HandledFailures.record("seatd_versions.prune_iter", failure)
            left.unchecked = true
        }
        if (!left.unchecked && left.stuck.isEmpty()) return null
        val named = if (left.stuck.isEmpty()) "" else " Left in place: ${left.stuck.joinToString(", ")}."
        return "seatd was installed, but some older versions could not be removed from $root.$named"
    }

    private fun hasExecutableBinary(binary: Path): Boolean =
        Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(binary)

    private fun hasPipeEntry(pipe: Path): Boolean = try {
        when {
            Files.isSymbolicLink(pipe) -> Files.readSymbolicLink(pipe) == Path.of(SEATD_BINARY)
            Files.isRegularFile(pipe, LinkOption.NOFOLLOW_LINKS) -> Files.isExecutable(pipe)
            else -> false
        }
    } catch (failure: IOException) {
        HandledFailures.record("seatd_versions.has_pipe_entry", failure)
        false
    }

    private fun hasAnyInstall(dir: Path): Boolean =
        ReleaseDirectories.isVersion(dir.fileName.toString()) &&
            (installed(dir.resolve(SEATD_BINARY)) || hasLegacySlimInstall(dir))

    private fun hasLegacySlimInstall(dir: Path): Boolean =
        Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(dir.resolve(SEATD_PIPE_BINARY), LinkOption.NOFOLLOW_LINKS)

    /** The version [current] takes over from: the newest older one that is installed. */
    fun previous(current: SeatdInstaller.Location): String? = newestInstalled(older(current))?.dir?.fileName?.toString()

    private fun older(current: SeatdInstaller.Location): List<VersionFolder> {
        val order = ReleaseOrder(current.version)
        return ReleaseDirectories.children(root).mapNotNull(::ordered)
            .filter { it.order < order }.sortedByDescending { it.order }
    }

    private fun newestInstalled(older: List<VersionFolder>): VersionFolder? = older.firstOrNull {
        installed(it.dir.resolve(SEATD_BINARY)) || hasLegacySlimInstall(it.dir)
    }

    private fun discardOld(current: SeatdInstaller.Location, left: Unpruned) {
        val older = older(current)
        val rollback = newestInstalled(older)
        val stale = older.filterNot { it == rollback }
        discardUnused(stale.map { it.dir }, left)
    }

    private fun discardUnused(stale: List<Path>, left: Unpruned) {
        if (stale.isEmpty()) return
        val activity = SeatdActivity(platform, root.toRealPath())
        for (dir in stale) {
            when (activity.usage(root.relativize(dir))) {
                SeatdUse.UNUSED -> discard(dir, left)
                SeatdUse.IN_USE -> Unit
                SeatdUse.UNKNOWN -> left.stuck.add("$dir (could not verify whether it is in use)")
            }
        }
    }

    private fun discard(dir: Path, left: Unpruned) {
        try {
            ReleaseDirectories.discard(dir)
        } catch (failure: IOException) {
            HandledFailures.record("seatd_versions.discard", failure)
            left.stuck.add(dir.toString())
        }
    }

    private fun ordered(dir: Path): VersionFolder? =
        dir.fileName.toString().takeIf(ReleaseDirectories::isVersion)?.let { VersionFolder(dir, ReleaseOrder(it)) }

    private data class VersionFolder(val dir: Path, val order: ReleaseOrder)

    /** Named copies we could not safely remove, plus any failure to list the copies. */
    private class Unpruned {
        val stuck = mutableListOf<String>()
        var unchecked = false
    }
}
