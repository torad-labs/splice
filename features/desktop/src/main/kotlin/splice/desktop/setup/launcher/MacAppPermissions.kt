// POSIX mode verification and repair (`0755` dirs + executable, `0644` metadata/icon) for OS app launchers.
package splice.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

internal object MacAppPermissions {
    public val readPerms: Set<PosixFilePermission> = REQUIRED_READ_PERMS + PosixFilePermission.OWNER_WRITE
    public val execPerms: Set<PosixFilePermission> = REQUIRED_EXEC_PERMS + PosixFilePermission.OWNER_WRITE

    public fun isPosix(): Boolean = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    /** Verifies and repairs exact POSIX modes (`0755` on bundle dirs + launcher executable, `0644` on `Info.plist`,
     *  `.splice-managed`, and optional icon). Returns true if any mode was repaired; throws [IOException] if any
     *  required entry is missing/symlinked or cannot be repaired so callers fail closed instead of claiming Current. */
    public fun repairBundlePerms(appDir: Path): Boolean {
        if (!isPosix()) return false
        val (execTargets, readTargets) = bundleTargets(appDir)
        var repaired = false
        for (target in execTargets) {
            if (ensureExactMode(target, execPerms)) repaired = true
        }
        for (target in readTargets) {
            if (ensureExactMode(target, readPerms)) repaired = true
        }
        return repaired
    }

    /** Read-only check confirming every required bundle directory, executable, and metadata file has shared-usable
     *  non-group/world-writable POSIX permissions (`0755` / `0644`). */
    public fun hasConformingBundlePerms(appDir: Path): Boolean {
        if (!isPosix()) return true
        return Cancellables.runCatchingBestEffort {
            val (execTargets, readTargets) = bundleTargets(appDir)
            val execOk = execTargets.all { path ->
                val perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                perms.containsAll(REQUIRED_EXEC_PERMS) && perms.none { it in FORBIDDEN_WRITE_PERMS }
            }
            val readOk = readTargets.all { path ->
                val perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                perms.containsAll(REQUIRED_READ_PERMS) && perms.none { it in FORBIDDEN_READ_PERMS }
            }
            execOk && readOk
        }.onFailure { HandledFailures.record("desktop.launchers.check_perms", it) }.getOrDefault(false)
    }

    /** TRUE when [file] has `0644`-compatible readable non-executable permissions on POSIX filesystems. */
    public fun hasReadableFilePerms(file: Path): Boolean {
        if (!isPosix()) return true
        return Cancellables.runCatchingBestEffort {
            val perms = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
            perms.containsAll(REQUIRED_READ_PERMS) && perms.none { it in FORBIDDEN_READ_PERMS }
        }.onFailure { HandledFailures.record("desktop.launchers.check_file_perms", it) }.getOrDefault(false)
    }

    private fun bundleTargets(appDir: Path): Pair<List<Path>, List<Path>> {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val macOsDir = contents.resolve(BUNDLE_MACOS)
        val resourcesDir = contents.resolve(BUNDLE_RESOURCES)
        val requiredDirs = listOf(appDir, contents, macOsDir)
        val exe = macOsDir.resolve(SIDE_BY_SIDE_DIR_NAME)
        val plist = contents.resolve(BUNDLE_PLIST)
        val marker = contents.resolve(BUNDLE_MANAGED_MARKER)
        val icon = resourcesDir.resolve(MacAppStaging.ICON_FILE)
        val badResources = Files.exists(resourcesDir, LinkOption.NOFOLLOW_LINKS) &&
            !MacAppBundleFiles.isRealDir(resourcesDir)
        val badIcon = Files.exists(icon, LinkOption.NOFOLLOW_LINKS) && !MacAppBundleFiles.isRealFile(icon)
        val valid = requiredDirs.all(MacAppBundleFiles::isRealDir) &&
            !badResources &&
            listOf(exe, plist, marker).all(MacAppBundleFiles::isRealFile) &&
            !badIcon
        if (!valid) throw IOException("missing or non-regular bundle entry in $appDir")
        val execTargets = listOfNotNull(
            appDir,
            contents,
            macOsDir,
            resourcesDir.takeIf(MacAppBundleFiles::isRealDir),
            exe,
        )
        val readTargets = listOfNotNull(plist, marker, icon.takeIf(MacAppBundleFiles::isRealFile))
        return execTargets to readTargets
    }

    private fun ensureExactMode(path: Path, wanted: Set<PosixFilePermission>): Boolean {
        if (Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) == wanted) return false
        MacAppMarker.applyPosixPerms(path, wanted)
        return true
    }
}

private val FORBIDDEN_WRITE_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.GROUP_WRITE,
    PosixFilePermission.OTHERS_WRITE,
)
private val REQUIRED_READ_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OTHERS_READ,
)
private val FORBIDDEN_READ_PERMS: Set<PosixFilePermission> = FORBIDDEN_WRITE_PERMS + setOf(
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_EXECUTE,
)
private val REQUIRED_EXEC_PERMS: Set<PosixFilePermission> = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_EXECUTE,
)
