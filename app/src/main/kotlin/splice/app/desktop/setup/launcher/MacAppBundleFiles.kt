// Symlink-safe, locked macOS `.app` bundle publication and refresh helpers for SideBySideLaunchers.
// Every new bundle is staged privately and published exclusively; every update and owner change runs under an
// advisory lock in the Applications root.
package splice.app.desktop.setup.launcher

import splice.app.desktop.setup.AppLauncherInstall
import splice.app.desktop.setup.AppLauncherRefresh
import splice.app.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Parameters for writing or updating a macOS `.app` bundle. */
internal data class MacBundleWriteSpec(
    val systemScope: Boolean,
    val env: EnvReader,
    val script: String,
    val iconAppsDir: Path? = null,
)

internal object MacAppBundleFiles {
    fun isRealDir(path: Path): Boolean = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    fun isRealFile(path: Path): Boolean = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

    /** TRUE only when [appDir] and its `Contents` are real directories (not symlinks) and `Contents/.splice-managed`
     *  is a real regular file carrying Splice's exact managed header. */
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

    /** Writes a complete macOS `.app` bundle under the Applications-root lock: newly created bundles are staged
     *  privately and published exclusively so a concurrent foreign directory is never adopted or overwritten;
     *  existing managed bundles update files and shared owners atomically under the lock. */
    fun writeMacBundle(appDir: Path, spec: MacBundleWriteSpec): AppLauncherInstall {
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
            AppLauncherInstall.Skipped("could not write app bundle at $appDir")
        }
    }

    /** Refreshes a managed bundle's launcher script and shared-owner list under the Applications-root lock. */
    fun refreshMacBundle(
        appDir: Path,
        systemScope: Boolean,
        env: EnvReader,
        wantedScript: String,
    ): AppLauncherRefresh {
        val parent = appDir.parent ?: return AppLauncherRefresh.Skipped("invalid bundle path $appDir")
        return try {
            MacAppLock.acquire(parent).use {
                if (!isWritableMacBundle(appDir)) {
                    return@use AppLauncherRefresh.Skipped("managed launcher at $appDir is not writable")
                }
                val scriptChanged = LauncherTemplates.rewriteMacScriptIfChanged(appDir, wantedScript)
                val ownerChanged = MacAppMarker.ensureSystemOwner(appDir, systemScope, env)
                if (scriptChanged || ownerChanged) {
                    AppLauncherRefresh.Refreshed(appDir)
                } else {
                    AppLauncherRefresh.Current(appDir)
                }
            }
        } catch (failure: IOException) {
            HandledFailures.record("desktop.launchers.refresh_mac_bundle", failure)
            AppLauncherRefresh.Skipped("could not refresh launcher at $appDir")
        }
    }

    private fun publishNewBundle(appDir: Path, parent: Path, spec: MacBundleWriteSpec): AppLauncherInstall {
        val staged = Files.createTempDirectory(parent, ".splice-app-stage-")
        return try {
            writeBundleContents(staged, spec, strictDirPerms = true)
            Files.move(staged, appDir)
            AppLauncherInstall.Installed(appDir)
        } catch (collision: FileAlreadyExistsException) {
            HandledFailures.record("desktop.launchers.publish_collision", collision)
            Cancellables.runCatchingBestEffort { MacAppMarker.deleteTreeNoFollow(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_publish_stage", it) }
            AppLauncherInstall.Skipped("left existing user app untouched at $appDir")
        } catch (failure: IOException) {
            Cancellables.runCatchingBestEffort { MacAppMarker.deleteTreeNoFollow(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_publish_stage", it) }
            throw failure
        }
    }

    private fun writeBundleContents(appDir: Path, spec: MacBundleWriteSpec, strictDirPerms: Boolean = false) {
        val contents = appDir.resolve(BUNDLE_CONTENTS)
        val macOsDir = contents.resolve("MacOS")
        val resourcesDir = contents.resolve("Resources")
        Files.createDirectories(macOsDir)
        Files.createDirectories(resourcesDir)
        if (!hasSafeBundleLayout(appDir)) throw IOException("unsafe symlink layout inside $appDir")
        MacAppStaging.applyBundleDirPerms(listOf(appDir, contents, macOsDir, resourcesDir), strictDirPerms)
        val hasIcon = MacAppStaging.copyMacIconIfPresent(spec.env, resourcesDir, spec.iconAppsDir)
        MacAppStaging.writeStagedFile(
            contents.resolve("Info.plist"),
            LauncherTemplates.macInfoPlist(hasIcon),
            sharedReadable = true,
        )
        MacAppStaging.writeStagedFile(macOsDir.resolve(SIDE_BY_SIDE_DIR_NAME), spec.script, executable = true)
        val marker = contents.resolve(BUNDLE_MANAGED_MARKER)
        val existingOwners = MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners).orEmpty()
        val me = MacAppMarker.ownerId(spec.env)
        val owners = if (spec.systemScope) existingOwners + me else setOf(me)
        MacAppStaging.writeStagedFile(marker, MacAppMarker.format(spec.systemScope, owners), sharedReadable = true)
    }
}

internal const val BUNDLE_MANAGED_COMMENT: String = "# Managed by splice"
internal const val BUNDLE_CONTENTS: String = "Contents"
internal const val BUNDLE_MANAGED_MARKER: String = ".splice-managed"
