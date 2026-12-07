// Locked retirement and isolated recursive removal of Splice-managed macOS `.app` bundles.
package splice.app.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

internal object MacAppRetirement {
    /** Releases [env]'s ownership from [appDir] under the Applications-root lock and removes the bundle via atomic
     *  isolation only when no other account owns it. */
    fun retireMacApp(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        val parent = appDir.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        return Cancellables.runCatchingBestEffort {
            MacAppLock.acquire(parent).use { retireLocked(appDir, systemScope, env) }
        }.onFailure { HandledFailures.record("desktop.launchers.retire_mac_app", it) }.getOrDefault(false)
    }

    fun removeDuplicateManagedUserApp(installedApp: Path, userApp: Path): Boolean {
        if (MacAppMarker.isSameLocation(installedApp, userApp) || !MacAppBundleFiles.isManagedMacApp(userApp)) {
            return false
        }
        val parent = userApp.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        return Cancellables.runCatchingBestEffort {
            MacAppLock.acquire(parent).use { deleteMacAppTree(userApp) }
        }.onFailure { HandledFailures.record("desktop.launchers.remove_duplicate_app", it) }.getOrDefault(false)
    }

    private fun retireLocked(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        val marker = appDir.resolve(BUNDLE_CONTENTS).resolve(BUNDLE_MANAGED_MARKER)
        val existing = if (MacAppBundleFiles.isManagedMacApp(appDir) && MacAppBundleFiles.hasSafeBundleLayout(appDir)) {
            MacAppMarker.readLines(marker)?.let(MacAppMarker::parseOwners)
        } else {
            null
        }
        return when {
            existing == null -> false
            !systemScope || existing.isEmpty() -> deleteMacAppTree(appDir)
            else -> retireSystemOwners(appDir, marker, existing, MacAppMarker.ownerId(env))
        }
    }

    private fun retireSystemOwners(appDir: Path, marker: Path, existing: Set<String>, owner: String): Boolean {
        val remaining = existing - owner
        if (remaining.isEmpty()) return deleteMacAppTree(appDir)
        if (remaining != existing && MacAppBundleFiles.isWritableMacBundle(appDir)) {
            MacAppStaging.writeStagedFile(
                marker,
                MacAppMarker.format(systemScope = true, owners = remaining),
                sharedReadable = true,
            )
        }
        return false
    }

    private fun deleteMacAppTree(appDir: Path): Boolean {
        if (!MacAppBundleFiles.isManagedMacApp(appDir) || !MacAppBundleFiles.hasSafeBundleLayout(appDir)) return false
        val retired = appDir.parent.resolve(".splice-app-retire-${UUID.randomUUID()}")
        Files.move(appDir, retired, StandardCopyOption.ATOMIC_MOVE)
        if (!MacAppBundleFiles.isManagedMacApp(retired)) {
            Cancellables.runCatchingBestEffort { Files.move(retired, appDir) }
                .onFailure { HandledFailures.record("desktop.launchers.restore_retired_app", it) }
            return false
        }
        MacAppMarker.deleteTreeNoFollow(retired)
        return true
    }
}
