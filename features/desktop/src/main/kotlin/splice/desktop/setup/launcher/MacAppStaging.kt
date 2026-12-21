// Symlink-safe staged file writes, exclusive creation, and icon copying for OS app launchers.
package splice.desktop.setup.launcher

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

internal object MacAppStaging {
    public const val ICON_FILE: String = "electron.icns"

    /** Creates an owner-only (`0700` on POSIX) staging workspace inside a verified real directory [parent]. */
    public fun createOwnerOnlyWorkDir(parent: Path, prefix: String): Path {
        if (!MacAppBundleFiles.isRealDir(parent)) {
            throw IOException("refusing to create staging workspace inside non-directory $parent")
        }
        return if (MacAppPermissions.isPosix()) {
            Files.createTempDirectory(parent, prefix, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR_PERMS))
        } else {
            Files.createTempDirectory(parent, prefix)
        }
    }

    /** Publish complete bytes with link(2), never replacing a concurrent claimant. */
    public fun writeExclusiveNewFile(dest: Path, content: String): Boolean {
        val parent = dest.parent?.takeIf(MacAppBundleFiles::isRealDir)
            ?: throw IOException("refusing to write through non-directory parent for $dest")
        val staged = Files.createTempFile(parent, ".splice-desktop-", ".tmp")
        return try {
            Files.writeString(staged, content)
            MacAppMarker.applyPosixPerms(staged, MacAppPermissions.readPerms)
            val publication = DesktopPublication { Files.createLink(dest, staged) }
            if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
                MacAppRetirement.displaceManagedDesktop(dest, publication)
            } else {
                publication.publish()
                true
            }
        } catch (collision: FileAlreadyExistsException) {
            HandledFailures.record("desktop.launchers.exclusive_file_collision", collision)
            false
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    /** Writes or replaces [dest] via a staged temp file inside its verified real parent directory, setting explicit
     *  POSIX permissions before moving so another UID can read shared metadata and execute the launcher. */
    public fun writeStagedFile(
        dest: Path,
        content: String,
        executable: Boolean = false,
        sharedReadable: Boolean = false,
    ) {
        val parent = dest.parent?.takeIf(MacAppBundleFiles::isRealDir)
            ?: throw IOException("refusing to write through non-directory parent for $dest")
        val staged = Files.createTempFile(parent, ".splice-stage-", ".tmp")
        try {
            Files.writeString(staged, content)
            when {
                executable -> MacAppMarker.applyPosixPerms(staged, MacAppPermissions.execPerms)
                sharedReadable -> MacAppMarker.applyPosixPerms(staged, MacAppPermissions.readPerms)
            }
            moveReplace(staged, dest)
        } catch (failure: IOException) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_stage", it) }
            throw failure
        }
    }

    /** Copies `Claude.app`'s icon into [resourcesDir] when present under [iconAppsDir] or `~/Applications`. */
    public fun copyMacIconIfPresent(env: EnvReader, resourcesDir: Path, iconAppsDir: Path?): Boolean {
        if (!MacAppBundleFiles.isRealDir(resourcesDir)) return false
        val iconDest = resourcesDir.resolve(ICON_FILE)
        if (Files.exists(iconDest, LinkOption.NOFOLLOW_LINKS) && !MacAppBundleFiles.isRealFile(iconDest)) {
            Files.deleteIfExists(iconDest)
        }
        val roots = listOfNotNull(iconAppsDir, UserHome.dir(env).resolve("Applications")).distinct()
        val source = roots.map { it.resolve("Claude.app/Contents/Resources/$ICON_FILE") }
            .firstOrNull { Files.isRegularFile(it) }
        if (source == null) return MacAppBundleFiles.isRealFile(iconDest)
        return Cancellables.runCatchingBestEffort {
            copyStagedReadable(source, iconDest)
            true
        }.onFailure { failure ->
            HandledFailures.record("desktop.launchers.copy_mac_icon", failure)
        }.getOrDefault(MacAppBundleFiles.isRealFile(iconDest))
    }

    private fun copyStagedReadable(source: Path, dest: Path) {
        val parent = dest.parent?.takeIf(MacAppBundleFiles::isRealDir)
            ?: throw IOException("refusing to copy into non-directory parent for $dest")
        val staged = Files.createTempFile(parent, ".splice-copy-", ".tmp")
        try {
            Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
            MacAppMarker.applyPosixPerms(staged, MacAppPermissions.readPerms)
            moveReplace(staged, dest)
        } catch (failure: IOException) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_copy_stage", it) }
            throw failure
        }
    }

    private fun moveReplace(staged: Path, dest: Path) {
        try {
            Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (fallback: AtomicMoveNotSupportedException) {
            HandledFailures.record("desktop.launchers.atomic_move_fallback", fallback)
            Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

private val OWNER_ONLY_DIR_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
)
