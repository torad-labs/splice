// Symlink-safe staged file writes, icon copying, and POSIX mode helpers for macOS `.app` and Linux `.desktop` files.
package splice.app.desktop.setup.launcher

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

internal object MacAppStaging {
    /** Writes or replaces [dest] via a staged temp file inside its verified real parent directory, setting explicit
     *  POSIX permissions before moving so another UID can read shared metadata and execute the launcher. */
    fun writeStagedFile(dest: Path, content: String, executable: Boolean = false, sharedReadable: Boolean = false) {
        val parent = dest.parent?.takeIf(MacAppBundleFiles::isRealDir)
            ?: throw IOException("refusing to write through non-directory parent for $dest")
        val staged = Files.createTempFile(parent, ".splice-stage-", ".tmp")
        try {
            Files.writeString(staged, content)
            when {
                executable -> MacAppMarker.applyPosixPerms(staged, BUNDLE_EXEC_PERMS)
                sharedReadable -> MacAppMarker.applyPosixPerms(staged, BUNDLE_READ_PERMS)
            }
            moveReplace(staged, dest)
        } catch (failure: IOException) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_stage", it) }
            throw failure
        }
    }

    /** Copies `Claude.app`'s icon into [resourcesDir] when present under [iconAppsDir] or `~/Applications`. */
    fun copyMacIconIfPresent(env: EnvReader, resourcesDir: Path, iconAppsDir: Path?): Boolean {
        if (!MacAppBundleFiles.isRealDir(resourcesDir)) return false
        val roots = listOfNotNull(iconAppsDir, UserHome.dir(env).resolve("Applications")).distinct()
        val source = roots.map { it.resolve("Claude.app/Contents/Resources/electron.icns") }
            .firstOrNull { Files.isRegularFile(it) }
            ?: return false
        return Cancellables.runCatchingBestEffort {
            val staged = Files.createTempFile(resourcesDir, ".splice-icon-", ".tmp")
            try {
                Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
                MacAppMarker.applyPosixPerms(staged, BUNDLE_READ_PERMS)
                moveReplace(staged, resourcesDir.resolve("electron.icns"))
                true
            } catch (failure: IOException) {
                Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                    .onFailure { HandledFailures.record("desktop.launchers.cleanup_icon_stage", it) }
                throw failure
            }
        }.onFailure { failure ->
            HandledFailures.record("desktop.launchers.copy_mac_icon", failure)
        }.getOrDefault(false)
    }

    /** Sets 0755 on bundle directories (strict on newly staged bundles, best-effort on existing multi-UID bundles). */
    fun applyBundleDirPerms(dirs: List<Path>, strict: Boolean) {
        dirs.forEach { dir ->
            if (strict) {
                MacAppMarker.applyPosixPerms(dir, BUNDLE_EXEC_PERMS)
            } else {
                Cancellables.runCatchingBestEffort { MacAppMarker.applyPosixPerms(dir, BUNDLE_EXEC_PERMS) }
                    .onFailure { HandledFailures.record("desktop.launchers.existing_dir_perms", it) }
            }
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

private val BUNDLE_READ_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OTHERS_READ,
)
private val BUNDLE_EXEC_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_EXECUTE,
)
