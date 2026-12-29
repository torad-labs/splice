// Locked retirement and isolated removal of Splice-managed macOS `.app` bundles and Linux `.desktop` files.
package splice.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.lifecycle.seatd.SeatdExchange
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

internal fun interface DesktopPublication {
    public fun publish()
}

internal object MacAppRetirement {
    /** Releases [env]'s ownership from [appDir] under the Applications-root lock and removes the bundle via atomic
     *  isolation only when no other account owns it. */
    public fun retireMacApp(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        val parent = appDir.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        return Cancellables.runCatchingBestEffort {
            MacAppLock.acquire(parent).use { retireLocked(appDir, systemScope, env) }
        }.onFailure { HandledFailures.record("desktop.launchers.retire_mac_app", it) }.getOrDefault(false)
    }

    public fun removeDuplicateManagedUserApp(installedApp: Path, userApp: Path): Boolean {
        if (MacAppMarker.isSameLocation(installedApp, userApp) || !MacAppBundleFiles.isManagedMacApp(userApp)) {
            return false
        }
        val parent = userApp.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        return Cancellables.runCatchingBestEffort {
            MacAppLock.acquire(parent).use { deleteMacAppTree(userApp) }
        }.onFailure { HandledFailures.record("desktop.launchers.remove_duplicate_app", it) }.getOrDefault(false)
    }

    /** Atomically isolates and removes a Splice-managed Linux `.desktop` file, restoring via kernel-atomic no-replace
     *  rename if an external writer replaced it before isolation. */
    public fun removeLinuxDesktop(target: Path): Boolean = displaceManagedDesktop(target) {}

    /** Verify the moved entry, not the old name. Restore it without replacement if publication cannot complete; once it
     *  has, the new entry stands, whether or not the old one can be deleted. */
    public fun displaceManagedDesktop(target: Path, publication: DesktopPublication): Boolean {
        val parent = target.parent?.takeIf(MacAppBundleFiles::isRealDir)
        if (parent == null || !MacAppMarker.isManagedDesktopFile(target)) {
            return false
        }
        val staged = parent.resolve(".splice-desktop-retire-${UUID.randomUUID()}")
        Files.move(target, staged, StandardCopyOption.ATOMIC_MOVE)
        try {
            if (MacAppMarker.isManagedDesktopFile(staged)) {
                publication.publish()
            } else {
                restoreDesktopEntry(staged, target)
                return false
            }
        } catch (failure: IOException) {
            restoreDesktopEntry(staged, target)
            throw failure
        }
        Cancellables.runCatchingBestEffort { Files.delete(staged) }
            .onFailure { HandledFailures.record("desktop.launchers.delete_displaced", it) }
        return true
    }

    private fun restoreDesktopEntry(staged: Path, target: Path) {
        try {
            restoreIsolatedEntry(staged, target)
        } catch (failure: IOException) {
            throw IOException("left $target untouched; displaced launcher preserved at $staged", failure)
        }
    }

    private fun restoreIsolatedEntry(staged: Path, target: Path) {
        val parent = target.parent?.takeIf(MacAppBundleFiles::isRealDir)
            ?: throw IOException("cannot restore $staged through non-directory parent for $target")
        val work = MacAppStaging.createOwnerOnlyWorkDir(parent, ".splice-restore-work-")
        try {
            SeatdExchange.moveNoReplace(staged, target, work)
        } finally {
            Cancellables.runCatchingBestEffort { MacAppMarker.deleteTreeNoFollow(work) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_restore_work", it) }
        }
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
            // Atomically restore the displaced non-managed entry if appDir is still vacant; preserve retired otherwise.
            Cancellables.runCatchingBestEffort { restoreIsolatedEntry(retired, appDir) }
                .onFailure { HandledFailures.record("desktop.launchers.restore_retired_app", it) }
            return false
        }
        MacAppMarker.deleteTreeNoFollow(retired)
        return true
    }
}
