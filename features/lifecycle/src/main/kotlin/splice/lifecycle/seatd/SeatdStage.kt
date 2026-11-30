package splice.lifecycle.seatd

import splice.core.util.HandledFailures
import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.seatd.SeatdInstaller.Location
import splice.lifecycle.seatd.SeatdInstaller.Result
import splice.lifecycle.upgrade.Downloaded
import splice.lifecycle.upgrade.QuietDownload
import splice.lifecycle.upgrade.UpgradeFetch
import splice.lifecycle.upgrade.UpgradeFetchFailed
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions

private val SEATD_BINARY_MODE = PosixFilePermissions.fromString("rwxr-xr-x")
private val BIN_LINKS = listOf(SEATD_BINARY, SEAT_BINARY)

/** Only a verified archive is read. The complete version directory is published with one rename. */
internal class SeatdStage(
    private val versions: SeatdVersions,
    private val binDir: Path,
    private val location: Location,
    private val fetch: UpgradeFetch,
    private val messages: SeatdInstallFailures,
) {
    fun install(asset: SeatdDownload): Result {
        val work = Files.createTempDirectory(versions.root, ".staging-")
        val cleanup: String?
        val result = try {
            install(asset, work)
        } finally {
            cleanup = cleanup(work)
        }
        return if (result is Result.Installed && cleanup != null) {
            result.copy(cleanupNotice = listOfNotNull(result.cleanupNotice, cleanup).joinToString(" "))
        } else {
            result
        }
    }

    private fun install(asset: SeatdDownload, work: Path): Result = try {
        val archive = work.resolve("download.tar.gz")
        when (fetch.download(asset.url, archive, asset.sha256, QuietDownload())) {
            Downloaded.Landed -> promote(archive, work)
            Downloaded.Absent -> messages.absent()
            is Downloaded.Mismatch -> messages.mismatch()
        }
    } catch (failure: UpgradeFetchFailed) {
        HandledFailures.record("seatd_stage.download", failure)
        messages.download()
    } catch (failure: IOException) {
        HandledFailures.record("seatd_stage.install_io", failure)
        messages.notWritable(versions.root)
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("seatd_stage.install_unsupported", failure)
        messages.notWritable(versions.root)
    }

    private fun promote(archive: Path, work: Path): Result {
        val payload = Files.createDirectory(work.resolve("files"))
        if (!SeatdArchive().unpack(archive, payload, location.version, versions.platform)) {
            return messages.invalidArchive()
        }
        Files.setPosixFilePermissions(payload.resolve(SEATD_BINARY), SEATD_BINARY_MODE)
        publishDirectory(payload, location.path.parent, work)
        SeatdBinLinks(versions.root, binDir).link(location.path.parent)
        return Result.Installed(location, versions.prune(location))
    }

    private fun publishDirectory(payload: Path, targetDir: Path, work: Path) {
        if (!Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            moveAtomic(payload, targetDir)
            return
        }
        if (!Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Cannot replace non-directory at $targetDir")
        }
        val replaced = work.resolve("replaced")
        moveAtomic(targetDir, replaced)
        try {
            moveAtomic(payload, targetDir)
        } catch (error: IOException) {
            restoreQuietly(replaced, targetDir)
            throw error
        }
    }

    private fun moveAtomic(from: Path, to: Path) {
        Files.move(from, to, ATOMIC_MOVE)
    }

    private fun restoreQuietly(replaced: Path, targetDir: Path) {
        try {
            moveAtomic(replaced, targetDir)
        } catch (failure: IOException) {
            // Best-effort rollback of the displaced directory; the original IOException is rethrown.
            HandledFailures.record("seatd_stage.rollback_restore", failure)
        }
    }

    private fun cleanup(work: Path): String? = try {
        ReleaseDirectories.discard(work)
        null
    } catch (failure: IOException) {
        HandledFailures.record("seatd_stage.cleanup_staging", failure)
        "The temporary seatd download could not be removed from $work."
    }
}

/** Links `~/.local/bin/seatd` and `seat` only when absent or already pointing inside [seatdRoot]. */
internal class SeatdBinLinks(private val seatdRoot: Path, private val binDir: Path) {
    fun link(versionDir: Path) {
        try {
            val normalizedBin = binDir.toAbsolutePath().normalize()
            if (Files.exists(normalizedBin, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(normalizedBin)) return
            Files.createDirectories(normalizedBin)
            for (name in BIN_LINKS) {
                val target = versionDir.resolve(name).toAbsolutePath().normalize()
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    linkOne(normalizedBin.resolve(name), target)
                }
            }
        } catch (failure: IOException) {
            // Linking into binDir is best-effort; the versioned install under seatdRoot is already live.
            HandledFailures.record("seatd_bin_links.link", failure)
        }
    }

    private fun linkOne(link: Path, target: Path) {
        if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            createLink(link, target)
            return
        }
        if (!Files.isSymbolicLink(link)) return
        val existing = Files.readSymbolicLink(link)
        if (!pointsInsideRoot(link, existing) || existing == target) return
        Files.deleteIfExists(link)
        try {
            createLink(link, target)
        } catch (failure: IOException) {
            HandledFailures.record("seatd_bin_links.relink", failure)
            restoreLink(link, existing)
        }
    }

    private fun pointsInsideRoot(link: Path, existingRaw: Path): Boolean {
        val resolved = link.parent.resolve(existingRaw).toAbsolutePath().normalize()
        val normalizedRoot = seatdRoot.toAbsolutePath().normalize()
        if (isChild(resolved, normalizedRoot)) return true
        val realRoot = try {
            normalizedRoot.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("seatd_bin_links.resolve_root", failure)
            return false
        }
        return isChild(resolved, realRoot)
    }

    private fun isChild(path: Path, root: Path): Boolean = path.startsWith(root) && path != root

    private fun createLink(link: Path, target: Path) {
        Files.createSymbolicLink(link, target)
    }

    private fun restoreLink(link: Path, target: Path) {
        try {
            createLink(link, target)
        } catch (failure: IOException) {
            // Best-effort restore of the previous Splice-owned symlink.
            HandledFailures.record("seatd_bin_links.restore_link", failure)
        }
    }
}
