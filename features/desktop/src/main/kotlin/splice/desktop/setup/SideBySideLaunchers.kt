// NEW: side-by-side-launchers. Installs and removes the optional OS application launcher for
// Claude (Splice):
//   - Linux: `${XDG_DATA_HOME:-$HOME/.local/share}/applications/ai.torad.claude-splice.desktop`
//     (the Freedesktop XDG Desktop Entry standard supported across distros, no root needed)
//   - macOS: `/Applications/Claude (Splice).app` when `/Applications` is writable and usable (falling
//     back to `~/Applications/Claude (Splice).app` when `/Applications` is read-only, redirected to a
//     sandbox, or blocked by a foreign or read-only bundle). System bundles are account-neutral so
//     multiple macOS accounts share one launcher safely without referencing any user's private `$HOME`.
//
// Scope is classified by the canonical parent directory so an aliased `~/Applications -> /Applications`
// stays system-scoped once and redirected user roots escaping home are refused.
package splice.desktop.setup

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.desktop.setup.launcher.LauncherTemplates
import splice.desktop.setup.launcher.MacAppBundleFiles
import splice.desktop.setup.launcher.MacAppLock
import splice.desktop.setup.launcher.MacAppMarker
import splice.desktop.setup.launcher.MacAppRetirement
import splice.desktop.setup.launcher.MacBundleWriteSpec
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Result of installing the optional OS Desktop application launcher. */
public sealed class AppLauncherInstall {
    public data class Installed(public val path: Path) : AppLauncherInstall()
    public data class Skipped(public val reason: String) : AppLauncherInstall()
}

/** Structured outcome of refreshing an existing Splice-managed OS Desktop application launcher. */
public sealed class AppLauncherRefresh {
    public data class Refreshed(public val path: Path) : AppLauncherRefresh()
    public data class Current(public val path: Path) : AppLauncherRefresh()

    /** System launcher refresh could not run or complete ([reason]), so the usable user fallback [path] was kept. */
    public data class Fallback(public val path: Path, public val reason: String) : AppLauncherRefresh()
    public data object Absent : AppLauncherRefresh()
    public data class Skipped(public val reason: String) : AppLauncherRefresh()
}

public class SideBySideLaunchers(
    private val env: EnvReader = EnvReader(System::getenv),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val javaBin: Path? = LauncherTemplates.currentJavaBin(),
    private val macSystemAppsDir: Path? = LauncherPaths.configuredMacAppsDir(env, osName),
) {
    private val mac: Boolean = osName.startsWith("Mac", ignoreCase = true)
    private val spliceBin: Path get() = InstallPaths(envReader = env).binDir.resolve("splice")

    /** Where the OS application launcher lives (or will install) on this platform. */
    public fun desktopLauncherPath(): Path = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir)
            ?: LauncherPaths.preferredMacAppPath(env, macSystemAppsDir)
    } else {
        LauncherPaths.linuxDesktopEntryPath(env)
    }

    /** Whether a usable Splice-managed Claude (Splice) OS application launcher exists on this platform. */
    public fun isInstalled(): Boolean = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir) != null
    } else {
        MacAppMarker.isManagedDesktopFile(LauncherPaths.linuxDesktopEntryPath(env))
    }

    /** Human-readable description of where the app launcher installs on this OS. */
    public fun platformHint(): String = if (mac) {
        if (LauncherPaths.canTargetSystemApp(LauncherPaths.systemMacAppPath(macSystemAppsDir), macSystemAppsDir)) {
            "/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        } else {
            "~/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        }
    } else {
        "~/.local/share/applications/$SIDE_BY_SIDE_DESKTOP_FILE"
    }

    /** Installs the OS application launcher pointing to `splice launch claude-desktop`. */
    public fun installDesktopApp(): AppLauncherInstall = if (mac) {
        installMacApp()
    } else {
        LauncherTemplates.installLinuxDesktop(LauncherPaths.linuxDesktopEntryPath(env), spliceBin)
    }

    /** Removes every Splice-managed OS application launcher owned solely by this account. Returns removed paths. */
    public fun removeManagedPaths(): List<Path> = if (mac) {
        removeManagedMacApps()
    } else if (MacAppRetirement.removeLinuxDesktop(LauncherPaths.linuxDesktopEntryPath(env))) {
        listOf(LauncherPaths.linuxDesktopEntryPath(env))
    } else {
        emptyList()
    }

    /** Removes the OS application launcher if (and only if) Splice created it. Returns true when removed. */
    public fun removeIfManaged(): Boolean = removeManagedPaths().isNotEmpty()

    /** Structured refresh of an existing Splice-managed OS application launcher, migrating a managed macOS
     *  `~/Applications` copy into `/Applications` when usable and reporting refusals/fallbacks explicitly. */
    public fun refreshManaged(): AppLauncherRefresh = if (mac) {
        refreshMacApp()
    } else {
        LauncherTemplates.refreshLinuxDesktop(LauncherPaths.linuxDesktopEntryPath(env), spliceBin)
    }

    /** Convenience wrapper returning the refreshed path when a managed launcher was updated, or null otherwise. */
    public fun refreshIfManaged(): Path? = (refreshManaged() as? AppLauncherRefresh.Refreshed)?.path

    private fun removeManagedMacApps(): List<Path> {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        val removed = mutableListOf<Path>()
        if (sysApp != null) {
            val scope = LauncherPaths.isSystemScope(sysApp, env, macSystemAppsDir)
            if (MacAppRetirement.retireMacApp(sysApp, systemScope = scope, env = env)) removed.add(sysApp)
        }
        val distinctUser = (sysApp == null || !MacAppMarker.isSameLocation(sysApp, userApp)) &&
            LauncherPaths.isSafeUserAppsRoot(userApp.parent, env)
        if (distinctUser && MacAppRetirement.retireMacApp(userApp, systemScope = false, env = env)) {
            removed.add(userApp)
        }
        return removed
    }

    private fun refreshMacApp(): AppLauncherRefresh {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        if (sysApp != null && MacAppBundleFiles.isManagedMacApp(sysApp)) {
            return refreshSystemMacApp(sysApp, userApp)
        }
        val redirectedUser = LauncherPaths.hasRedirectedUserRoot(sysApp, userApp, env)
        return when {
            redirectedUser && Files.exists(userApp, LinkOption.NOFOLLOW_LINKS) ->
                AppLauncherRefresh.Skipped("refusing redirected user Applications root at ${userApp.parent}")
            redirectedUser || !MacAppBundleFiles.isManagedMacApp(userApp) -> AppLauncherRefresh.Absent
            LauncherPaths.canMigrateToSystemApps(sysApp, userApp, macSystemAppsDir) ->
                MacFallbackOutcomes.fromMigration(installMacApp(), userApp)
            else -> MacAppBundleFiles.refreshMacBundle(
                userApp,
                systemScope = false,
                env = env,
                wantedScript = LauncherTemplates.macExecScript(systemScope = false, spliceBin, javaBin),
                iconAppsDir = macSystemAppsDir,
            )
        }
    }

    private fun refreshSystemMacApp(sysApp: Path, userApp: Path): AppLauncherRefresh {
        val sameAsUser = MacAppMarker.isSameLocation(sysApp, userApp)
        if (!MacAppBundleFiles.isWritableMacBundle(sysApp)) {
            return fallbackToUserApp(userApp, sameAsUser, "managed launcher at $sysApp is not writable")
        }
        val systemScope = LauncherPaths.isSystemScope(sysApp, env, macSystemAppsDir)
        val wanted = LauncherTemplates.macExecScript(systemScope, spliceBin, javaBin)
        val refreshed = MacAppBundleFiles.refreshMacBundle(sysApp, systemScope, env, wanted, macSystemAppsDir)
        if (refreshed is AppLauncherRefresh.Skipped ||
            !MacAppBundleFiles.isUsableForAccount(sysApp, systemScope, env)
        ) {
            val why = (refreshed as? AppLauncherRefresh.Skipped)?.reason
                ?: "shared launcher at $sysApp is not usable for this account"
            return fallbackToUserApp(userApp, sameAsUser, why)
        }
        val cleanedDup = LauncherPaths.isSafeUserAppsRoot(userApp.parent, env) &&
            MacAppRetirement.removeDuplicateManagedUserApp(sysApp, userApp)
        return if (cleanedDup && refreshed is AppLauncherRefresh.Current) {
            AppLauncherRefresh.Refreshed(sysApp)
        } else {
            refreshed
        }
    }

    private fun fallbackToUserApp(userApp: Path, sameAsUser: Boolean, reason: String): AppLauncherRefresh {
        if (sameAsUser || !LauncherPaths.isSafeUserAppsRoot(userApp.parent, env)) {
            return AppLauncherRefresh.Skipped(reason)
        }
        if (MacAppBundleFiles.isManagedMacApp(userApp)) {
            val wanted = LauncherTemplates.macExecScript(systemScope = false, spliceBin, javaBin)
            val refreshed = MacAppBundleFiles.refreshMacBundle(userApp, false, env, wanted, macSystemAppsDir)
            return MacFallbackOutcomes.fromExistingUserRefresh(refreshed, userApp, reason)
        }
        return MacFallbackOutcomes.fromFreshUserInstall(installUserMacApp(userApp), reason)
    }

    private fun installMacApp(): AppLauncherInstall {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        if (sysApp != null && LauncherPaths.canTargetSystemApp(sysApp, macSystemAppsDir)) {
            val systemScope = LauncherPaths.isSystemScope(sysApp, env, macSystemAppsDir)
            val script = LauncherTemplates.macExecScript(systemScope, spliceBin, javaBin)
            val spec = MacBundleWriteSpec(systemScope, env, script, macSystemAppsDir)
            val outcome = MacAppBundleFiles.writeMacBundle(sysApp, spec)
            if (outcome is AppLauncherInstall.Installed &&
                MacAppBundleFiles.isUsableForAccount(sysApp, systemScope, env)
            ) {
                if (LauncherPaths.isSafeUserAppsRoot(userApp.parent, env)) {
                    MacAppRetirement.removeDuplicateManagedUserApp(sysApp, userApp)
                }
                return outcome
            }
            if (MacAppMarker.isSameLocation(sysApp, userApp)) {
                return if (outcome is AppLauncherInstall.Skipped) {
                    outcome
                } else {
                    AppLauncherInstall.Skipped("shared launcher at $sysApp is not usable for this account")
                }
            }
        }
        return installUserMacApp(userApp)
    }

    private fun installUserMacApp(userApp: Path): AppLauncherInstall {
        if (!LauncherPaths.isSafeUserAppsRoot(userApp.parent, env)) {
            return AppLauncherInstall.Skipped("refusing redirected user Applications root at ${userApp.parent}")
        }
        val script = LauncherTemplates.macExecScript(systemScope = false, spliceBin, javaBin)
        val spec = MacBundleWriteSpec(systemScope = false, env, script, macSystemAppsDir)
        return MacAppBundleFiles.writeMacBundle(userApp, spec)
    }
}

private object MacFallbackOutcomes {
    fun fromMigration(migrated: AppLauncherInstall, userApp: Path): AppLauncherRefresh = when (migrated) {
        is AppLauncherInstall.Installed -> AppLauncherRefresh.Refreshed(migrated.path)
        is AppLauncherInstall.Skipped -> if (MacAppBundleFiles.isUsableMacApp(userApp)) {
            AppLauncherRefresh.Fallback(userApp, migrated.reason)
        } else {
            AppLauncherRefresh.Skipped("${migrated.reason}; retained $userApp")
        }
    }

    fun fromExistingUserRefresh(
        userRefresh: AppLauncherRefresh,
        userApp: Path,
        reason: String,
    ): AppLauncherRefresh = when (userRefresh) {
        is AppLauncherRefresh.Refreshed -> userRefresh
        is AppLauncherRefresh.Current -> AppLauncherRefresh.Fallback(userApp, reason)
        is AppLauncherRefresh.Fallback -> userRefresh
        is AppLauncherRefresh.Skipped -> if (MacAppBundleFiles.isUsableMacApp(userApp)) {
            AppLauncherRefresh.Fallback(userApp, "$reason; ${userRefresh.reason}")
        } else {
            AppLauncherRefresh.Skipped("$reason; retained $userApp (${userRefresh.reason})")
        }
        AppLauncherRefresh.Absent -> AppLauncherRefresh.Skipped(reason)
    }

    fun fromFreshUserInstall(fallback: AppLauncherInstall, reason: String): AppLauncherRefresh = when (fallback) {
        is AppLauncherInstall.Installed -> AppLauncherRefresh.Refreshed(fallback.path)
        is AppLauncherInstall.Skipped -> AppLauncherRefresh.Skipped("$reason; ${fallback.reason}")
    }
}

internal object LauncherPaths {
    /** Where an applications-menu entry named [file] is kept for this account on Linux. */
    fun linuxDesktopEntryPath(env: EnvReader, file: String = SIDE_BY_SIDE_DESKTOP_FILE): Path {
        val home = UserHome.dir(env).toAbsolutePath().normalize()
        val configured = env(XDG_DATA_HOME)?.takeIf { it.isNotBlank() }
            ?.let { Path.of(it).toAbsolutePath().normalize() }
        val dataHome = configured?.takeUnless { isUnderTempRoot(home) && !isUnderTempRoot(it) }
            ?: home.resolve(".local").resolve("share")
        return dataHome.resolve("applications").resolve(file)
    }

    fun configuredMacAppsDir(env: EnvReader, osName: String): Path? {
        val override = System.getProperty(MAC_APPS_DIR_PROPERTY)?.takeIf(String::isNotBlank)
            ?: env(MAC_APPS_DIR_ENV)?.takeIf(String::isNotBlank)
        if (override != null) return Path.of(override)
        return if (isRealMacUserHome(env, osName)) Path.of(MAC_SYSTEM_APPS) else null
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

    fun installedMacAppPath(env: EnvReader, systemAppsDir: Path?): Path? {
        val sysApp = systemMacAppPath(systemAppsDir)
        if (sysApp != null && MacAppBundleFiles.isUsableMacApp(sysApp)) return sysApp
        val userApp = userMacAppPath(env)
        val usableUser = isSafeUserAppsRoot(userApp.parent, env) && MacAppBundleFiles.isUsableMacApp(userApp)
        return if (usableUser) userApp else null
    }

    /** Classifies scope by canonical parent directory: `/Applications` or any configured system root outside home is
     *  always system-scoped, even when `~/Applications` aliases it. */
    fun isSystemScope(appDir: Path, env: EnvReader, systemAppsDir: Path?): Boolean {
        val realParent = MacAppMarker.realPathOrSelf(appDir.parent)
        val realHome = MacAppMarker.realPathOrSelf(UserHome.dir(env))
        if (realParent == MacAppMarker.realPathOrSelf(Path.of(MAC_SYSTEM_APPS))) return true
        val realConfigured = systemAppsDir?.let(MacAppMarker::realPathOrSelf) ?: return false
        return realParent == realConfigured && !realParent.startsWith(realHome)
    }

    /** TRUE only when `~/Applications` is absent or a real directory contained inside the user's home. */
    fun isSafeUserAppsRoot(userAppsDir: Path, env: EnvReader): Boolean {
        if (!Files.exists(userAppsDir, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(userAppsDir) || !MacAppBundleFiles.isRealDir(userAppsDir)) return false
        val realHome = MacAppMarker.realPathOrSelf(UserHome.dir(env))
        return MacAppMarker.realPathOrSelf(userAppsDir).startsWith(realHome)
    }

    fun hasRedirectedUserRoot(sysApp: Path?, userApp: Path, env: EnvReader): Boolean =
        (sysApp == null || !MacAppMarker.isSameLocation(sysApp, userApp)) &&
            !isSafeUserAppsRoot(userApp.parent, env)

    /** Defaults to `/Applications` only when the effective home matches the OS account's real home (resolved by
     *  effective OS UID independently of `$HOME`/`-Duser.home`) with no temp-directory overrides; fails closed to
     *  private otherwise. */
    private fun isRealMacUserHome(env: EnvReader, osName: String): Boolean {
        val home = UserHome.dir(env).toAbsolutePath().normalize()
        val realHome = MacAppMarker.realPathOrSelf(home)
        val underTemp = isUnderTempRoot(home) || isUnderTempRoot(realHome)
        val accountHome = if (underTemp || hasTempOverride(env)) {
            null
        } else {
            MacAppLock.resolveOsAccountHome(osName)
        }
        return accountHome != null && realHome == MacAppMarker.realPathOrSelf(accountHome)
    }

    private fun hasTempOverride(env: EnvReader): Boolean = SANDBOX_ENV_KEYS.any { key ->
        val value = env(key)?.takeIf(String::isNotBlank) ?: return@any false
        val path = Path.of(value).toAbsolutePath().normalize()
        isUnderTempRoot(path) || isUnderTempRoot(MacAppMarker.realPathOrSelf(path))
    }

    private fun isUnderTempRoot(path: Path): Boolean {
        val tmpProp = System.getProperty("java.io.tmpdir")?.takeIf(String::isNotBlank)?.let {
            Path.of(it).toAbsolutePath().normalize()
        }
        val roots = buildList {
            addAll(TEMP_ROOTS)
            if (tmpProp != null) {
                add(tmpProp)
                add(MacAppMarker.realPathOrSelf(tmpProp))
            }
        }
        return roots.any { path.startsWith(it) }
    }
}

private const val XDG_DATA_HOME = "XDG_DATA_HOME"
private const val MAC_SYSTEM_APPS = "/Applications"
public const val MAC_APPS_DIR_PROPERTY: String = "splice.macApplicationsDir"
public const val MAC_APPS_DIR_ENV: String = "SPLICE_MAC_APPLICATIONS_DIR"
private val SANDBOX_ENV_KEYS = listOf("SPLICE_BIN_DIR", "SPLICE_SHARE_DIR", "SPLICE_STATE_DIR", "XDG_CONFIG_HOME")
private val TEMP_ROOTS = listOf(
    Path.of("/tmp"),
    Path.of("/private/tmp"),
    Path.of("/var/tmp"),
    Path.of("/private/var/tmp"),
    Path.of("/var/folders"),
    Path.of("/private/var/folders"),
)
