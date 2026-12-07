// Locked retirement and isolated removal of Splice-managed macOS `.app` bundles and Linux `.desktop` files.
package splice.app.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.lifecycle.seatd.SeatdExchange
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.isSymbolicLink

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

    /** Atomically isolates and removes a Splice-managed Linux `.desktop` file, restoring via kernel-atomic no-replace
     *  creation (`link(2)` / `symlink(2)` / `RENAME_NOREPLACE`) if an external writer replaced it before isolation. */
    fun removeLinuxDesktop(target: Path): Boolean {
        val parent = target.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        if (!MacAppMarker.isManagedDesktopFile(target)) return false
        return Cancellables.runCatchingBestEffort {
            val staged = parent.resolve(".splice-desktop-retire-${UUID.randomUUID()}")
            Files.move(target, staged, StandardCopyOption.ATOMIC_MOVE)
            if (MacAppMarker.isManagedDesktopFile(staged)) {
                Files.deleteIfExists(staged)
            } else {
                restoreNonManagedEntry(staged, target)
                false
            }
        }.onFailure { HandledFailures.record("desktop.launchers.remove_linux_desktop", it) }.getOrDefault(false)
    }

    private fun restoreNonManagedEntry(staged: Path, target: Path) {
        val restored = Cancellables.runCatchingBestEffort {
            when {
                staged.isSymbolicLink() -> {
                    Files.createSymbolicLink(target, Files.readSymbolicLink(staged))
                    true
                }
                Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS) -> {
                    Files.createLink(target, staged)
                    true
                }
                else -> restoreIsolatedDirectory(staged, target)
            }
        }.onFailure { HandledFailures.record("desktop.launchers.restore_linux_desktop", it) }.getOrDefault(false)
        if (restored && Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
            Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) }
                .onFailure { HandledFailures.record("desktop.launchers.cleanup_restored_desktop", it) }
        }
    }

    private fun restoreIsolatedDirectory(staged: Path, target: Path): Boolean {
        val parent = target.parent?.takeIf(MacAppBundleFiles::isRealDir) ?: return false
        val work = MacAppStaging.createOwnerOnlyWorkDir(parent, ".splice-restore-work-")
        return try {
            SeatdExchange.moveNoReplace(staged, target, work)
            true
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
            Cancellables.runCatchingBestEffort { restoreIsolatedDirectory(retired, appDir) }
                .onFailure { HandledFailures.record("desktop.launchers.restore_retired_app", it) }
            return false
        }
        MacAppMarker.deleteTreeNoFollow(retired)
        return true
    }
}
