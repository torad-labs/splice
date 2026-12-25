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
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions

private val SEATD_BINARY_MODE = PosixFilePermissions.fromString("rwxr-xr-x")
private val BIN_LINKS = listOf(SEATD_BINARY, SEAT_BINARY)

// Who installed this seatd, then the command that updates it: what `seatd upgrade` says when it declines.
private const val SEATD_MANAGED_FILE = ".managed-by"
private const val SEATD_MANAGED_TEXT = "splice\nsplice setup --update\n"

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
        val leftovers = Leftovers()
        val result = try {
            install(asset, work, leftovers)
        } finally {
            leftovers.discard(work, "The temporary seatd download")
        }
        val notice = leftovers.notice() ?: return result
        return when (result) {
            is Result.Installed ->
                result.copy(cleanupNotice = listOfNotNull(result.cleanupNotice, notice).joinToString(" "))
            is Result.Failed -> result.copy(message = "${result.message} $notice")
            is Result.AlreadyInstalled -> result
        }
    }

    private fun install(asset: SeatdDownload, work: Path, leftovers: Leftovers): Result = try {
        val archive = work.resolve("download.tar.gz")
        when (fetch.download(asset.url, archive, asset.sha256, QuietDownload())) {
            Downloaded.Landed -> promote(archive, work, asset, leftovers)
            Downloaded.Absent -> messages.absent()
            is Downloaded.Mismatch -> messages.mismatch()
        }
    } catch (failure: UpgradeFetchFailed) {
        HandledFailures.record("seatd_stage.download", failure)
        messages.download()
    } catch (failure: SeatdExchangeFailed) {
        HandledFailures.record("seatd_stage.exchange", failure)
        messages.atomicActivation(location.path.parent, failure.why)
    } catch (failure: AtomicMoveNotSupportedException) {
        HandledFailures.record("seatd_stage.atomic_activation", failure)
        messages.atomicActivation(location.path.parent)
    } catch (failure: IOException) {
        HandledFailures.record("seatd_stage.install_io", failure)
        messages.notWritable(versions.root)
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("seatd_stage.install_unsupported", failure)
        messages.notWritable(versions.root)
    }

    private fun promote(archive: Path, work: Path, asset: SeatdDownload, leftovers: Leftovers): Result {
        val payload = Files.createDirectory(work.resolve("files"))
        if (!SeatdArchive().unpack(archive, payload, location.version, versions.platform)) {
            return messages.invalidArchive()
        }
        Files.setPosixFilePermissions(payload.resolve(SEATD_BINARY), SEATD_BINARY_MODE)
        Files.createFile(payload.resolve(asset.receipt))
        // seatd's own updater reads this and leaves the folder alone. Two updaters on one copy end with the older
        // of their two builds over a database the newer one already changed.
        Files.writeString(payload.resolve(SEATD_MANAGED_FILE), SEATD_MANAGED_TEXT)
        val previous = versions.previous(location).takeUnless { versions.installed(location.path) }
        val rollback = publishDirectory(payload, location.path.parent, work, leftovers)
        SeatdBinLinks(versions.root, binDir).link(location.path.parent)
        return Result.Installed(location, versions.prune(location, rollback), previous?.let(::daemonNotice))
    }

    private fun daemonNotice(previous: String): String? = SeatdDatabaseMove().notice(previous, location.version)

    private fun publishDirectory(payload: Path, targetDir: Path, work: Path, leftovers: Leftovers): Path? {
        if (!Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(payload, targetDir, ATOMIC_MOVE)
            return null
        }
        if (!Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Cannot replace non-directory at $targetDir")
        }
        // The old directory lands outside staging in the same operation that makes the new one live.
        val saved = versions.newRollback(location.version)
        try {
            Files.move(payload, saved, ATOMIC_MOVE)
            SeatdExchange.swap(saved, targetDir, work, versions.platform)
        } catch (failure: IOException) {
            leftovers.discard(saved, "The unfinished seatd update")
            throw failure
        }
        return saved
    }
}

/** Folders this install made and could not remove. They are named to the person next to whatever else went wrong. */
private class Leftovers {
    private val notes = mutableListOf<String>()

    fun discard(path: Path, what: String) {
        try {
            ReleaseDirectories.discard(path)
        } catch (failure: IOException) {
            HandledFailures.record("seatd_stage.cleanup", failure)
            notes += "$what could not be removed from $path."
        }
    }

    fun notice(): String? = notes.takeIf { it.isNotEmpty() }?.joinToString(" ")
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
