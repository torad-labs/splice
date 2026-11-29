package splice.lifecycle.seatd

import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.upgrade.ReleaseOrder
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val SEATD_BINARY = "seatd"
internal const val SEAT_BINARY = "seat"
internal const val SEATD_PIPE_BINARY = "seatd-pipe"

internal val seatdBinaryNames = setOf(
    SEATD_BINARY,
    SEAT_BINARY,
    SEATD_PIPE_BINARY,
    "seatd-daemon",
    "seatd-holder",
    "seatd-attach",
    "seatd-send",
    "seatd-web",
)

/** Layout and retention for the seatd bundle. Each running launcher keeps the executable it started from. */
internal class SeatdVersions(val root: Path, val platform: SeatdPlatform) {
    fun location(version: String): SeatdInstaller.Location =
        SeatdInstaller.Location(root.resolve(version).resolve(SEATD_BINARY), version)

    fun installed(path: Path): Boolean {
        val dir = path.parent ?: return false
        return !Files.isSymbolicLink(root) &&
            Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) &&
            hasExecutableBinary(dir.resolve(SEATD_BINARY)) &&
            hasPipeEntry(dir.resolve(SEATD_PIPE_BINARY))
    }

    fun hasInstallation(): Boolean = try {
        !Files.isSymbolicLink(root) && ReleaseDirectories.children(root).any(::hasAnyInstall)
    } catch (_: IOException) {
        false
    } catch (_: UncheckedIOException) {
        false
    }

    fun prune(current: SeatdInstaller.Location): String? = try {
        if (discardOld(current)) null else cleanupNotice()
    } catch (_: IOException) {
        cleanupNotice()
    } catch (_: UncheckedIOException) {
        cleanupNotice()
    }

    private fun hasExecutableBinary(binary: Path): Boolean =
        Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(binary)

    private fun hasPipeEntry(pipe: Path): Boolean = try {
        when {
            Files.isSymbolicLink(pipe) -> Files.readSymbolicLink(pipe) == Path.of(SEATD_BINARY)
            Files.isRegularFile(pipe, LinkOption.NOFOLLOW_LINKS) -> Files.isExecutable(pipe)
            else -> false
        }
    } catch (_: IOException) {
        false
    }

    private fun hasAnyInstall(dir: Path): Boolean =
        ReleaseDirectories.isVersion(dir.fileName.toString()) &&
            (installed(dir.resolve(SEATD_BINARY)) || hasLegacySlimInstall(dir))

    private fun hasLegacySlimInstall(dir: Path): Boolean =
        Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(dir.resolve(SEATD_PIPE_BINARY), LinkOption.NOFOLLOW_LINKS)

    private fun discardOld(current: SeatdInstaller.Location): Boolean {
        val order = ReleaseOrder(current.version)
        val older = ReleaseDirectories.children(root).mapNotNull(::ordered)
            .filter { it.order < order }.sortedByDescending { it.order }
        val rollback = older.firstOrNull {
            installed(it.dir.resolve(SEATD_BINARY)) || hasLegacySlimInstall(it.dir)
        }
        val stale = older.filterNot { it == rollback }
        return stale.isEmpty() || discardUnused(stale)
    }

    private fun discardUnused(stale: List<VersionFolder>): Boolean {
        val activity = SeatdActivity(platform, root.toRealPath())
        var checked = true
        for ((dir) in stale) {
            when (activity.usage(dir.fileName)) {
                SeatdUse.UNUSED -> ReleaseDirectories.discard(dir)
                SeatdUse.IN_USE -> Unit
                SeatdUse.UNKNOWN -> checked = false
            }
        }
        return checked
    }

    private fun ordered(dir: Path): VersionFolder? =
        dir.fileName.toString().takeIf(ReleaseDirectories::isVersion)?.let { VersionFolder(dir, ReleaseOrder(it)) }

    private fun cleanupNotice(): String =
        "seatd was installed, but some older versions could not be removed from $root."

    private data class VersionFolder(val dir: Path, val order: ReleaseOrder)
}
