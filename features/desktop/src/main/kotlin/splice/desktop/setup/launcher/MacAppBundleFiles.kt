// Symlink-safe, locked macOS `.app` bundle publication and refresh helpers for SideBySideLaunchers.
// New bundles are completely staged inside an owner-only (`0700`) temporary workspace and published in one
// kernel-atomic no-replace syscall (`renamex_np(..., RENAME_EXCL)` on macOS, `renameat2(..., RENAME_NOREPLACE)` on
// Linux) so a concurrent foreign file, symlink, or even empty directory is never replaced and Finder/LaunchServices
// never observe an incomplete unmarked bundle.
package splice.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import splice.lifecycle.seatd.SeatdExchange
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Parameters for writing or updating a macOS `.app` bundle. */
internal data class MacBundleWriteSpec(
    public val systemScope: Boolean,
    public val env: EnvReader,
    public val script: String,
    public val iconAppsDir: Path? = null,
)

internal object MacAppBundleFiles {
    public fun isRealDir(path: Path): Boolean = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    public fun isRealFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

    /** TRUE only when [appDir] and its `Contents` are real directories (not symlinks) and `Contents/.splice-managed`
     *  is a real regular file carrying Splice's exact managed header. */
    public fun isManagedMacApp(appDir: Path): Boolean {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val realBundle = isRealDir(appDir) && isRealDir(contents)
        return realBundle && MacAppMarker.readLines(contents.resolve(BUNDLE_MANAGED_MARKER)) != null
    }

    /** Verifies every bundle directory slot is either absent or a real non-symlink directory. */
    public fun hasSafeBundleLayout(appDir: Path): Boolean {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val dirs = listOf(appDir, contents, contents.resolve(BUNDLE_MACOS), contents.resolve(BUNDLE_RESOURCES))
        return dirs.all { dir -> !Files.exists(dir, LinkOption.NOFOLLOW_LINKS) || isRealDir(dir) }
    }

    /** TRUE when [appDir] is a complete, readable, executable Splice-managed bundle with conforming POSIX modes. */
    public fun isUsableMacApp(appDir: Path): Boolean {
        if (!isManagedMacApp(appDir) || !hasSafeBundleLayout(appDir)) return false
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val exe = contents.resolve(BUNDLE_MACOS).resolve(SIDE_BY_SIDE_DIR_NAME)
        val plist = contents.resolve(BUNDLE_PLIST)
        return isRealFile(plist) &&
            isRealFile(exe) &&
            Files.isExecutable(exe) &&
            MacAppPermissions.hasConformingBundlePerms(appDir)
    }

    /** TRUE when [appDir] is usable on disk and, for system-scoped bundles, lists [env]'s account among its owners. */
    public fun isUsableForAccount(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        if (!isUsableMacApp(appDir)) return false
        if (!systemScope) return true
        val marker = appDir.resolve(BUNDLE_CONTENTS).resolve(BUNDLE_MANAGED_MARKER)
        val owners = MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners).orEmpty()
        return MacAppMarker.ownerId(env) in owners
    }

    /** TRUE when [appDir] is a Splice-managed bundle whose directories are real and writable by this process. */
    public fun isWritableMacBundle(appDir: Path): Boolean {
        if (!isManagedMacApp(appDir) || !hasSafeBundleLayout(appDir)) return false
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val subdirs = listOf(contents.resolve(BUNDLE_MACOS), contents.resolve(BUNDLE_RESOURCES)).filter(::isRealDir)
        return (listOf(appDir, contents) + subdirs).all(Files::isWritable)
    }

    /** Writes a complete macOS `.app` bundle under the Applications-root lock: newly created bundles are staged
     *  privately and published via kernel-atomic no-replace rename (`RENAME_EXCL` / `RENAME_NOREPLACE`); existing
     *  managed bundles update files, owners, and POSIX modes atomically under the lock. */
    public fun writeMacBundle(appDir: Path, spec: MacBundleWriteSpec): AppLauncherInstall {
        val parent = appDir.parent ?: return AppLauncherInstall.Skipped("invalid bundle path $appDir")
        return try {
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(parent)
            MacAppLock.acquire(parent).use {
                when {
                    !Files.exists(appDir, LinkOption.NOFOLLOW_LINKS) -> publishNewBundle(appDir, parent, spec)
                    !isManagedMacApp(appDir) || !hasSafeBundleLayout(appDir) ->
                        AppLauncherInstall.Skipped("left existing user app untouched at $appDir")
                    else -> {
                        writeBundleContents(appDir, spec)
                        AppLauncherInstall.Installed(appDir)
                    }
                }
            }
        } catch (failure: IOException) {
            HandledFailures.record("desktop.launchers.write_mac_bundle", failure)
            AppLauncherInstall.Skipped("could not write app bundle at $appDir (${SafeFailureText.render(failure)})")
        }
    }

    /** Refreshes a managed bundle's `Info.plist`, launcher script, shared-owner list, and POSIX modes (`0644`
     *  metadata/icon, `0755` dirs and executable) under the Applications-root lock; fails closed to
     *  [AppLauncherRefresh.Skipped] if any step or permission repair fails. */
    public fun refreshMacBundle(
        appDir: Path,
        systemScope: Boolean,
        env: EnvReader,
        wantedScript: String,
        iconAppsDir: Path? = null,
    ): AppLauncherRefresh {
        val parent = appDir.parent ?: return AppLauncherRefresh.Skipped("invalid bundle path $appDir")
        return try {
            MacAppLock.acquire(parent).use { refreshLocked(appDir, systemScope, env, wantedScript, iconAppsDir) }
        } catch (failure: IOException) {
            HandledFailures.record("desktop.launchers.refresh_mac_bundle", failure)
            AppLauncherRefresh.Skipped("could not refresh launcher at $appDir (${SafeFailureText.render(failure)})")
        }
    }

    private fun refreshLocked(
        appDir: Path,
        systemScope: Boolean,
        env: EnvReader,
        wantedScript: String,
        iconAppsDir: Path?,
    ): AppLauncherRefresh {
        if (!isWritableMacBundle(appDir)) {
            return AppLauncherRefresh.Skipped("managed launcher at $appDir is not writable")
        }
        val changed = listOf(
            ensurePlistAndIcon(appDir, env, iconAppsDir),
            LauncherTemplates.rewriteMacScriptIfChanged(appDir, wantedScript),
            MacAppMarker.ensureSystemOwner(appDir, systemScope, env),
            MacAppPermissions.repairBundlePerms(appDir),
        ).any { it }
        return if (!isUsableForAccount(appDir, systemScope, env)) {
            AppLauncherRefresh.Skipped("managed launcher at $appDir is not usable after refresh")
        } else if (changed) {
            AppLauncherRefresh.Refreshed(appDir)
        } else {
            AppLauncherRefresh.Current(appDir)
        }
    }

    private fun ensurePlistAndIcon(appDir: Path, env: EnvReader, iconAppsDir: Path?): Boolean {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val resourcesDir = contents.resolve(BUNDLE_RESOURCES)
        val iconPath = resourcesDir.resolve(MacAppStaging.ICON_FILE)
        var changed = false
        if (Files.exists(iconPath, LinkOption.NOFOLLOW_LINKS) && !isRealFile(iconPath)) {
            Files.deleteIfExists(iconPath)
            changed = true
        }
        val hasIcon = if (isRealFile(iconPath)) {
            true
        } else {
            Files.createDirectories(resourcesDir)
            MacAppStaging.copyMacIconIfPresent(env, resourcesDir, iconAppsDir).also { if (it) changed = true }
        }
        val plist = contents.resolve(BUNDLE_PLIST)
        val wantedPlist = LauncherTemplates.macInfoPlist(hasIcon)
        if (LauncherTemplates.readTextOrNull(plist) != wantedPlist) {
            MacAppStaging.writeStagedFile(plist, wantedPlist, sharedReadable = true)
            changed = true
        }
        return changed
    }

    private fun publishNewBundle(appDir: Path, parent: Path, spec: MacBundleWriteSpec): AppLauncherInstall {
        val work = MacAppStaging.createOwnerOnlyWorkDir(parent, ".splice-app-stage-")
        return try {
            val staged = Files.createDirectory(work.resolve("bundle"))
            writeBundleContents(staged, spec)
            SeatdExchange.moveNoReplace(staged, appDir, work)
            AppLauncherInstall.Installed(appDir)
        } catch (collision: FileAlreadyExistsException) {
            HandledFailures.record("desktop.launchers.publish_collision", collision)
            AppLauncherInstall.Skipped("left existing user app untouched at $appDir")
        } finally {
            Cancellables.runCatchingBestEffort { MacAppMarker.deleteTreeNoFollow(work) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_publish_stage", it) }
        }
    }

    private fun writeBundleContents(appDir: Path, spec: MacBundleWriteSpec) {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val macOsDir = contents.resolve(BUNDLE_MACOS)
        val resourcesDir = contents.resolve(BUNDLE_RESOURCES)
        Files.createDirectories(macOsDir)
        Files.createDirectories(resourcesDir)
        if (!hasSafeBundleLayout(appDir)) throw IOException("unsafe symlink layout inside $appDir")
        val hasIcon = MacAppStaging.copyMacIconIfPresent(spec.env, resourcesDir, spec.iconAppsDir)
        MacAppStaging.writeStagedFile(
            contents.resolve(BUNDLE_PLIST),
            LauncherTemplates.macInfoPlist(hasIcon),
            sharedReadable = true,
        )
        MacAppStaging.writeStagedFile(macOsDir.resolve(SIDE_BY_SIDE_DIR_NAME), spec.script, executable = true)
        val marker = contents.resolve(BUNDLE_MANAGED_MARKER)
        val existingOwners = MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners).orEmpty()
        val me = MacAppMarker.ownerId(spec.env)
        val owners = if (spec.systemScope) existingOwners + me else setOf(me)
        MacAppStaging.writeStagedFile(marker, MacAppMarker.format(spec.systemScope, owners), sharedReadable = true)
        MacAppPermissions.repairBundlePerms(appDir)
    }
}

internal const val BUNDLE_MANAGED_COMMENT: String = "# Managed by splice"
internal const val BUNDLE_CONTENTS: String = "Contents"
internal const val BUNDLE_MACOS: String = "MacOS"
internal const val BUNDLE_RESOURCES: String = "Resources"
internal const val BUNDLE_PLIST: String = "Info.plist"
internal const val BUNDLE_MANAGED_MARKER: String = ".splice-managed"
