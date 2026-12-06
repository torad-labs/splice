// NEW: side-by-side-launchers. Installs and removes the optional OS application launcher for
// Claude (Splice):
//   - Linux: `${XDG_DATA_HOME:-$HOME/.local/share}/applications/ai.torad.claude-splice.desktop`
//     (the Freedesktop XDG Desktop Entry standard supported across distros, no root needed)
//   - macOS: `/Applications/Claude (Splice).app` when `/Applications` is writable and usable (falling
//     back to `~/Applications/Claude (Splice).app` when `/Applications` is read-only, redirected to a
//     sandbox, or blocked by a foreign or read-only bundle). System bundles are account-neutral so
//     multiple macOS accounts share one launcher safely without referencing any user's private `$HOME`.
//
// Each launcher carries a splice-managed marker so `splice uninstall` removes only launchers Splice
// wrote (and respects multi-user ownership on shared `/Applications` bundles) without overwriting or
// deleting user-authored launchers.
package splice.app.desktop.setup

import splice.app.desktop.setup.launcher.LauncherTemplates
import splice.app.desktop.setup.launcher.MacAppBundleFiles
import splice.app.desktop.setup.launcher.MacAppMarker
import splice.core.config.InstallPaths
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Result of installing the optional OS Desktop application launcher. */
internal sealed class AppLauncherInstall {
    data class Installed(val path: Path) : AppLauncherInstall()
    data class Skipped(val reason: String) : AppLauncherInstall()
}

internal class SideBySideLaunchers(
    private val env: EnvReader = EnvReader(System::getenv),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val javaBin: Path? = LauncherTemplates.currentJavaBin(),
    private val osUserName: String = System.getProperty("user.name").orEmpty(),
    private val macSystemAppsDir: Path? = LauncherPaths.configuredMacAppsDir(env, osUserName),
) {
    private val mac: Boolean = osName.startsWith("Mac", ignoreCase = true)

    /** Where the OS application launcher lives (or will install) on this platform. */
    fun desktopLauncherPath(): Path = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir)
            ?: LauncherPaths.preferredMacAppPath(env, macSystemAppsDir)
    } else {
        LauncherPaths.linuxDesktopEntryPath(env)
    }

    /** Whether a Splice-managed Claude (Splice) OS application launcher exists on this platform. */
    fun isInstalled(): Boolean = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir) != null
    } else {
        MacAppMarker.isManagedDesktopFile(LauncherPaths.linuxDesktopEntryPath(env))
    }

    /** Human-readable description of where the app launcher installs on this OS. */
    fun platformHint(): String = if (mac) {
        if (LauncherPaths.canTargetSystemApp(LauncherPaths.systemMacAppPath(macSystemAppsDir), macSystemAppsDir)) {
            "/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        } else {
            "~/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        }
    } else {
        "~/.local/share/applications/$SIDE_BY_SIDE_DESKTOP_FILE"
    }

    /** Installs the OS application launcher pointing to `splice launch claude-desktop`. */
    fun installDesktopApp(): AppLauncherInstall = if (mac) installMacApp() else installLinuxDesktop()

    /** Removes every Splice-managed OS application launcher owned solely by this account. Returns removed paths. */
    fun removeManagedPaths(): List<Path> = if (mac) {
        removeManagedMacApps()
    } else if (MacAppMarker.removeLinuxDesktop(LauncherPaths.linuxDesktopEntryPath(env))) {
        listOf(LauncherPaths.linuxDesktopEntryPath(env))
    } else {
        emptyList()
    }

    /** Removes the OS application launcher if (and only if) Splice created it. Returns true when removed. */
    fun removeIfManaged(): Boolean = removeManagedPaths().isNotEmpty()

    /** Rewrites an existing Splice-managed OS application launcher when its script/entry is outdated, migrates a
     *  managed macOS `~/Applications` bundle into `/Applications` when usable, and falls back to `~/Applications` if
     *  a managed system bundle is read-only. Leaves absent or user-authored launchers untouched. */
    fun refreshIfManaged(): Path? = if (mac) refreshMacApp() else refreshLinuxDesktop()

    private fun removeManagedMacApps(): List<Path> {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        val removed = mutableListOf<Path>()
        val separateSystem = sysApp != null && !MacAppMarker.isSameLocation(sysApp, userApp)
        if (separateSystem && MacAppBundleFiles.retireMacApp(sysApp, systemScope = true, env = env)) {
            removed.add(sysApp)
        }
        if (MacAppBundleFiles.retireMacApp(userApp, systemScope = false, env = env)) {
            removed.add(userApp)
        }
        return removed
    }

    private fun refreshMacApp(): Path? {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        return when {
            sysApp != null && MacAppBundleFiles.isManagedMacApp(sysApp) -> refreshSystemMacApp(sysApp, userApp)
            !MacAppBundleFiles.isManagedMacApp(userApp) -> null
            LauncherPaths.canMigrateToSystemApps(sysApp, userApp, macSystemAppsDir) ->
                (installMacApp() as? AppLauncherInstall.Installed)?.path
            !MacAppBundleFiles.isWritableMacBundle(userApp) -> null
            LauncherTemplates.rewriteMacScriptIfChanged(
                userApp,
                LauncherTemplates.macExecScript(systemScope = false, spliceBin(), javaBin),
            ) -> userApp
            else -> null
        }
    }

    private fun refreshSystemMacApp(sysApp: Path, userApp: Path): Path? {
        val sameAsUser = MacAppMarker.isSameLocation(sysApp, userApp)
        if (!MacAppBundleFiles.isWritableMacBundle(sysApp)) {
            if (sameAsUser) return null
            val fallbackScript = LauncherTemplates.macExecScript(systemScope = false, spliceBin(), javaBin)
            val fallback = MacAppBundleFiles.writeMacBundle(userApp, systemScope = false, env, fallbackScript)
            return (fallback as? AppLauncherInstall.Installed)?.path
        }
        val systemScope = !sameAsUser
        val wanted = LauncherTemplates.macExecScript(systemScope, spliceBin(), javaBin)
        val scriptChanged = LauncherTemplates.rewriteMacScriptIfChanged(sysApp, wanted)
        val ownerChanged = MacAppMarker.ensureSystemOwner(sysApp, systemScope, env)
        val cleanedDup = MacAppBundleFiles.removeDuplicateManagedUserApp(sysApp, userApp)
        val changed = scriptChanged || ownerChanged
        return if (changed || cleanedDup) sysApp else null
    }

    private fun refreshLinuxDesktop(): Path? {
        val target = LauncherPaths.linuxDesktopEntryPath(env)
        val managed = MacAppMarker.isManagedDesktopFile(target)
        val wanted = LauncherTemplates.linuxDesktopEntry(spliceBin())
        return if (managed && LauncherTemplates.readTextOrNull(target) != wanted) {
            installLinuxDesktop()
            target
        } else {
            null
        }
    }

    private fun spliceBin(): Path = InstallPaths(envReader = env).binDir.resolve("splice")

    private fun installLinuxDesktop(): AppLauncherInstall {
        val target = LauncherPaths.linuxDesktopEntryPath(env)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !MacAppMarker.isManagedDesktopFile(target)) {
            return AppLauncherInstall.Skipped("left existing user launcher untouched at $target")
        }
        Files.createDirectories(target.parent)
        MacAppBundleFiles.writeStagedFile(target, LauncherTemplates.linuxDesktopEntry(spliceBin()))
        return AppLauncherInstall.Installed(target)
    }

    private fun installMacApp(): AppLauncherInstall {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        if (sysApp != null && LauncherPaths.canTargetSystemApp(sysApp, macSystemAppsDir)) {
            val sameAsUser = MacAppMarker.isSameLocation(sysApp, userApp)
            val systemScope = !sameAsUser
            val script = LauncherTemplates.macExecScript(systemScope, spliceBin(), javaBin)
            val outcome = MacAppBundleFiles.writeMacBundle(sysApp, systemScope, env, script)
            if (outcome is AppLauncherInstall.Installed) {
                MacAppBundleFiles.removeDuplicateManagedUserApp(sysApp, userApp)
                return outcome
            }
            if (sameAsUser) return outcome
        }
        val userScript = LauncherTemplates.macExecScript(systemScope = false, spliceBin(), javaBin)
        return MacAppBundleFiles.writeMacBundle(userApp, systemScope = false, env, userScript)
    }
}

private object LauncherPaths {
    fun linuxDesktopEntryPath(env: EnvReader): Path {
        val dataHome = env(XDG_DATA_HOME)?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: UserHome.dir(env).resolve(".local").resolve("share")
        return dataHome.resolve("applications").resolve(SIDE_BY_SIDE_DESKTOP_FILE)
    }

    fun configuredMacAppsDir(env: EnvReader, osUserName: String): Path? {
        val override = System.getProperty(MAC_APPS_DIR_PROPERTY)?.takeIf(String::isNotBlank)
            ?: env(MAC_APPS_DIR_ENV)?.takeIf(String::isNotBlank)
        if (override != null) return Path.of(override)
        return if (isRealMacUserHome(env, osUserName)) Path.of(MAC_SYSTEM_APPS) else null
    }

    fun canTargetSystemApp(sysApp: Path?, systemAppsDir: Path?): Boolean {
        val writableRoot = systemAppsDir != null &&
            MacAppBundleFiles.isRealDir(systemAppsDir) &&
            Files.isWritable(systemAppsDir)
        if (sysApp == null || !writableRoot) return false
        return !Files.exists(sysApp, LinkOption.NOFOLLOW_LINKS) || MacAppBundleFiles.isWritableMacBundle(sysApp)
    }

    fun canMigrateToSystemApps(sysApp: Path?, userApp: Path, systemAppsDir: Path?): Boolean =
        sysApp != null &&
            canTargetSystemApp(sysApp, systemAppsDir) &&
            !MacAppMarker.isSameLocation(sysApp, userApp) &&
            !Files.exists(sysApp, LinkOption.NOFOLLOW_LINKS)

    fun systemMacAppPath(systemAppsDir: Path?): Path? = systemAppsDir?.resolve("$SIDE_BY_SIDE_APP_NAME.app")

    fun userMacAppPath(env: EnvReader): Path =
        UserHome.dir(env).resolve("Applications").resolve("$SIDE_BY_SIDE_APP_NAME.app")

    fun preferredMacAppPath(env: EnvReader, systemAppsDir: Path?): Path {
        val sysApp = systemMacAppPath(systemAppsDir)
        return if (canTargetSystemApp(sysApp, systemAppsDir)) requireNotNull(sysApp) else userMacAppPath(env)
    }

    fun installedMacAppPath(env: EnvReader, systemAppsDir: Path?): Path? =
        listOfNotNull(systemMacAppPath(systemAppsDir), userMacAppPath(env))
            .distinctBy { it.toAbsolutePath().normalize() }
            .firstOrNull(MacAppBundleFiles::isManagedMacApp)

    /** Positive allowlist: defaults to `/Applications` only for the real OS account's single-level macOS home with no
     *  redirected HOME (even when `-Duser.home=$HOME` was passed by `install.sh`) and no temp-directory Splice
     *  overrides, so tests and redirected sandboxes never touch `/Applications`. */
    private fun isRealMacUserHome(env: EnvReader, osUserName: String): Boolean {
        val home = UserHome.dir(env).toAbsolutePath().normalize()
        val unredirected = osUserName.isNotBlank() &&
            !hasTempOverride(env) &&
            home == UserHome.processDir(env).toAbsolutePath().normalize()
        if (!unredirected) return false
        val realHome = realPathOrSelf(home)
        val matchesUser = isDirectMacUserHome(realHome) && realHome.fileName?.toString() == osUserName
        return matchesUser && !isUnderTempRoot(home) && !isUnderTempRoot(realHome)
    }

    private fun isDirectMacUserHome(path: Path): Boolean =
        (path.startsWith(Path.of("/Users")) && path.nameCount == MAC_USER_HOME_DEPTH) ||
            (path.startsWith(Path.of("/private/Users")) && path.nameCount == MAC_PRIVATE_USER_HOME_DEPTH)

    private fun hasTempOverride(env: EnvReader): Boolean = SANDBOX_ENV_KEYS.any { key ->
        val value = env(key)?.takeIf(String::isNotBlank) ?: return@any false
        val path = Path.of(value).toAbsolutePath().normalize()
        isUnderTempRoot(path) || isUnderTempRoot(realPathOrSelf(path))
    }

    private fun realPathOrSelf(path: Path): Path = Cancellables.runCatchingBestEffort {
        if (Files.exists(path)) path.toRealPath() else path
    }.onFailure { failure ->
        HandledFailures.record("desktop.launchers.real_path", failure)
    }.getOrDefault(path)

    private fun isUnderTempRoot(path: Path): Boolean {
        val tmpProp = System.getProperty("java.io.tmpdir")?.takeIf(String::isNotBlank)?.let {
            Path.of(it).toAbsolutePath().normalize()
        }
        val roots = buildList {
            addAll(TEMP_ROOTS)
            if (tmpProp != null) {
                add(tmpProp)
                add(realPathOrSelf(tmpProp))
            }
        }
        return roots.any { path.startsWith(it) }
    }
}

private const val XDG_DATA_HOME = "XDG_DATA_HOME"
private const val MAC_SYSTEM_APPS = "/Applications"
internal const val MAC_APPS_DIR_PROPERTY = "splice.macApplicationsDir"
internal const val MAC_APPS_DIR_ENV = "SPLICE_MAC_APPLICATIONS_DIR"

// why: a real macOS home is a single-level `/Users/<name>` (2 path components), never a nested sandbox path.
private const val MAC_USER_HOME_DEPTH = 2

// why: macOS `/Users` resolves to `/private/Users/<name>` (3 path components) under `toRealPath()`.
private const val MAC_PRIVATE_USER_HOME_DEPTH = 3
private val SANDBOX_ENV_KEYS = listOf("SPLICE_BIN_DIR", "SPLICE_SHARE_DIR", "SPLICE_STATE_DIR", "XDG_CONFIG_HOME")
private val TEMP_ROOTS = listOf(
    Path.of("/tmp"),
    Path.of("/private/tmp"),
    Path.of("/var/tmp"),
    Path.of("/private/var/tmp"),
    Path.of("/var/folders"),
    Path.of("/private/var/folders"),
)
