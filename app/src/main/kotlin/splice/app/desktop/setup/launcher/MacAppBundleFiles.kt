// Symlink-safe macOS `.app` bundle and Linux `.desktop` file helpers for SideBySideLaunchers.
// Every directory, marker, write, and delete uses NOFOLLOW_LINKS and staged temp-file replacement so an existing
// symlink inside a bundle can never redirect a write, chmod, or recursive removal outside the bundle.
package splice.app.desktop.setup.launcher

import splice.app.desktop.setup.AppLauncherInstall
import splice.app.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

internal object MacAppBundleFiles {
    fun isRealDir(path: Path): Boolean = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    fun isRealFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

    /** TRUE only when [appDir] and its `Contents` are real directories (not symlinks) and `Contents/.splice-managed`
     *  is a real regular file carrying Splice's managed header. */
    fun isManagedMacApp(appDir: Path): Boolean {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val realBundle = isRealDir(appDir) && isRealDir(contents)
        return realBundle && MacAppMarker.readLines(contents.resolve(BUNDLE_MANAGED_MARKER)) != null
    }

    /** Verifies every bundle directory slot is either absent or a real non-symlink directory. */
    fun hasSafeBundleLayout(appDir: Path): Boolean {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val dirs = listOf(appDir, contents, contents.resolve("MacOS"), contents.resolve("Resources"))
        return dirs.all { dir -> !Files.exists(dir, LinkOption.NOFOLLOW_LINKS) || isRealDir(dir) }
    }

    /** TRUE when [appDir] is a Splice-managed bundle whose directories are real and writable by this process. */
    fun isWritableMacBundle(appDir: Path): Boolean {
        if (!isManagedMacApp(appDir) || !hasSafeBundleLayout(appDir)) return false
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val subdirs = listOf(contents.resolve("MacOS"), contents.resolve("Resources")).filter(::isRealDir)
        return (listOf(appDir, contents) + subdirs).all(Files::isWritable)
    }

    /** Writes or replaces [dest] via a staged temp file inside its verified real parent directory, never writing or
     *  chmodding through a pre-existing symlink at [dest]. */
    fun writeStagedFile(dest: Path, content: String, executable: Boolean = false) {
        val parent = dest.parent?.takeIf(::isRealDir)
            ?: throw IOException("refusing to write through non-directory parent for $dest")
        val staged = Files.createTempFile(parent, ".splice-stage-", ".tmp")
        try {
            Files.writeString(staged, content)
            if (executable) {
                HandledFailures.recordResult(
                    Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(staged, BUNDLE_EXEC_PERMS) },
                    "desktop.launchers.set_exec_perms",
                )
            }
            moveReplace(staged, dest)
        } catch (failure: IOException) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
            throw failure
        }
    }

    /** Writes a complete macOS `.app` bundle safely via staged replacement, preserving existing system owners. */
    fun writeMacBundle(appDir: Path, systemScope: Boolean, env: EnvReader, script: String): AppLauncherInstall {
        val exists = Files.exists(appDir, LinkOption.NOFOLLOW_LINKS)
        val blocked = exists && (!isManagedMacApp(appDir) || !hasSafeBundleLayout(appDir))
        if (blocked) return AppLauncherInstall.Skipped("left existing user app untouched at $appDir")
        return try {
            writeBundleContents(appDir, systemScope, env, script)
            AppLauncherInstall.Installed(appDir)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.launchers.write_mac_bundle", failure)
            AppLauncherInstall.Skipped("could not write app bundle at $appDir")
        }
    }

    private fun writeBundleContents(appDir: Path, systemScope: Boolean, env: EnvReader, script: String) {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val macOsDir = contents.resolve("MacOS")
        val resourcesDir = contents.resolve("Resources")
        Files.createDirectories(macOsDir)
        Files.createDirectories(resourcesDir)
        if (!hasSafeBundleLayout(appDir)) throw IOException("unsafe symlink layout inside $appDir")
        val hasIcon = copyMacIconIfPresent(env, resourcesDir)
        writeStagedFile(contents.resolve("Info.plist"), LauncherTemplates.macInfoPlist(hasIcon))
        writeStagedFile(macOsDir.resolve(SIDE_BY_SIDE_DIR_NAME), script, executable = true)
        val marker = contents.resolve(BUNDLE_MANAGED_MARKER)
        val existingOwners = MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners).orEmpty()
        val me = MacAppMarker.ownerId(env)
        val owners = if (systemScope) existingOwners + me else setOf(me)
        writeStagedFile(marker, MacAppMarker.format(systemScope, owners))
    }

    private fun copyMacIconIfPresent(env: EnvReader, resourcesDir: Path): Boolean {
        if (!isRealDir(resourcesDir)) return false
        val source = listOf(
            Path.of("/Applications/Claude.app/Contents/Resources/electron.icns"),
            UserHome.dir(env).resolve("Applications/Claude.app/Contents/Resources/electron.icns"),
        ).firstOrNull { Files.isRegularFile(it) } ?: return false
        return Cancellables.runCatchingBestEffort {
            val staged = Files.createTempFile(resourcesDir, ".splice-icon-", ".tmp")
            try {
                Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
                moveReplace(staged, resourcesDir.resolve("electron.icns"))
                true
            } catch (failure: IOException) {
                Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                throw failure
            }
        }.onFailure { failure ->
            HandledFailures.record("desktop.launchers.copy_mac_icon", failure)
        }.getOrDefault(false)
    }

    /** Releases [env]'s ownership from [appDir] and removes the bundle only when no other account owns it. */
    fun retireMacApp(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        val marker = appDir.resolve(BUNDLE_CONTENTS).resolve(BUNDLE_MANAGED_MARKER)
        val existing = if (isManagedMacApp(appDir)) {
            MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners)
        } else {
            null
        }
        return when {
            existing == null -> false
            !systemScope || existing.isEmpty() -> deleteMacAppTree(appDir)
            else -> retireOwnedSystemApp(appDir, marker, existing, MacAppMarker.ownerId(env))
        }
    }

    private fun retireOwnedSystemApp(appDir: Path, marker: Path, existing: Set<String>, owner: String): Boolean {
        val remaining = existing - owner
        if (remaining.isEmpty()) return deleteMacAppTree(appDir)
        if (remaining != existing && isWritableMacBundle(appDir)) {
            Cancellables.runCatchingBestEffort {
                writeStagedFile(marker, MacAppMarker.format(systemScope = true, owners = remaining))
            }.onFailure { HandledFailures.record("desktop.launchers.update_marker_owners", it) }
        }
        return false
    }

    fun removeDuplicateManagedUserApp(installedApp: Path, userApp: Path): Boolean {
        if (!isManagedMacApp(userApp) || MacAppMarker.isSameLocation(installedApp, userApp)) return false
        return deleteMacAppTree(userApp)
    }

    private fun deleteMacAppTree(appDir: Path): Boolean = Cancellables.runCatchingBestEffort {
        if (!isManagedMacApp(appDir)) return@runCatchingBestEffort false
        Files.walk(appDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
        true
    }.onFailure { failure ->
        HandledFailures.record("desktop.launchers.remove_mac_app", failure)
    }.getOrDefault(false)

    private fun moveReplace(staged: Path, dest: Path) {
        try {
            Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (fallback: AtomicMoveNotSupportedException) {
            HandledFailures.record("desktop.launchers.atomic_move_fallback", fallback)
            Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal const val BUNDLE_MANAGED_COMMENT: String = "# Managed by splice"
internal const val BUNDLE_CONTENTS: String = "Contents"
internal const val BUNDLE_MANAGED_MARKER: String = ".splice-managed"
private val BUNDLE_EXEC_PERMS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_EXECUTE,
)
