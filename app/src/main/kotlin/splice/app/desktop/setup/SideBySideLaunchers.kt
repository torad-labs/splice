// NEW: side-by-side-launchers. Installs and removes the optional OS application launcher for
// Claude (Splice):
//   - Linux: `${XDG_DATA_HOME:-$HOME/.local/share}/applications/ai.torad.claude-splice.desktop`
//     (the Freedesktop XDG Desktop Entry standard supported across distros, no root needed)
//   - macOS: `/Applications/Claude (Splice).app` when `/Applications` is writable (and HOME is not
//     redirected to a sandbox), falling back to `~/Applications/Claude (Splice).app`
//
// Each launcher carries a splice-managed marker so `splice uninstall` removes only launchers
// Splice wrote and never overwrites or deletes a user-authored launcher.
package splice.app.desktop.setup

import splice.core.config.InstallPaths
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

/** Result of installing the optional OS Desktop application launcher. */
internal sealed class AppLauncherInstall {
    data class Installed(val path: Path) : AppLauncherInstall()
    data class Skipped(val reason: String) : AppLauncherInstall()
}

internal class SideBySideLaunchers(
    private val env: EnvReader = EnvReader(System::getenv),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val javaBin: Path? = LauncherTemplates.currentJavaBin(),
    private val macSystemAppsDir: Path? = LauncherPaths.configuredMacAppsDir(env),
) {
    private val mac: Boolean = osName.startsWith("Mac", ignoreCase = true)

    /** Where the OS application launcher lives (or will install) on this platform. */
    fun desktopLauncherPath(): Path = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir)
            ?: LauncherPaths.preferredMacAppPath(env, macSystemAppsDir)
    } else {
        LauncherPaths.linuxDesktopEntryPath(env)
    }

    /** Whether a Claude (Splice) OS application launcher exists in any recognized location on this platform. */
    fun isInstalled(): Boolean = if (mac) {
        LauncherPaths.installedMacAppPath(env, macSystemAppsDir) != null
    } else {
        Files.isRegularFile(LauncherPaths.linuxDesktopEntryPath(env))
    }

    /** Human-readable description of where the app launcher installs on this OS. */
    fun platformHint(): String = if (mac) {
        if (LauncherPaths.canWriteSystemApps(macSystemAppsDir)) {
            "/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        } else {
            "~/Applications/$SIDE_BY_SIDE_APP_NAME.app"
        }
    } else {
        "~/.local/share/applications/$SIDE_BY_SIDE_DESKTOP_FILE"
    }

    /** Installs the OS application launcher pointing to `splice launch claude-desktop`. */
    fun installDesktopApp(): AppLauncherInstall = if (mac) installMacApp() else installLinuxDesktop()

    /** Removes every Splice-managed OS application launcher found on this platform. Returns the removed paths. */
    fun removeManagedPaths(): List<Path> = if (mac) {
        MacAppFiles.removeManagedMacApps(LauncherPaths.macCandidates(env, macSystemAppsDir))
    } else if (MacAppFiles.removeLinuxDesktop(LauncherPaths.linuxDesktopEntryPath(env))) {
        listOf(LauncherPaths.linuxDesktopEntryPath(env))
    } else {
        emptyList()
    }

    /** Removes the OS application launcher if (and only if) Splice created it. Returns true when removed. */
    fun removeIfManaged(): Boolean = removeManagedPaths().isNotEmpty()

    /** Rewrites an existing Splice-managed OS application launcher when its script/entry is outdated, and migrates a
     *  managed macOS `~/Applications` bundle into `/Applications` when writable. Leaves absent or user-authored
     *  launchers untouched; returns the updated path or null when nothing changed. */
    fun refreshIfManaged(): Path? = if (mac) refreshMacApp() else refreshLinuxDesktop()

    private fun refreshMacApp(): Path? {
        val sysApp = LauncherPaths.systemMacAppPath(macSystemAppsDir)
        val userApp = LauncherPaths.userMacAppPath(env)
        val wanted = LauncherTemplates.macExecScript(spliceBin(), javaBin)
        return when {
            sysApp != null && MacAppFiles.isManagedMacApp(sysApp) -> refreshSystemMacApp(sysApp, userApp, wanted)
            !MacAppFiles.isManagedMacApp(userApp) -> null
            LauncherPaths.canMigrateToSystemApps(sysApp, userApp, macSystemAppsDir) ->
                (installMacApp() as? AppLauncherInstall.Installed)?.path
            LauncherTemplates.rewriteMacScriptIfChanged(userApp, wanted) -> userApp
            else -> null
        }
    }

    private fun refreshSystemMacApp(sysApp: Path, userApp: Path, wanted: String): Path? {
        val rewrote = LauncherTemplates.rewriteMacScriptIfChanged(sysApp, wanted)
        val cleanedDup = MacAppFiles.removeDuplicateManagedUserApp(sysApp, userApp)
        return if (rewrote || cleanedDup) sysApp else null
    }

    private fun refreshLinuxDesktop(): Path? {
        val target = LauncherPaths.linuxDesktopEntryPath(env)
        val managed = Files.isRegularFile(target) && MacAppFiles.isManagedDesktopFile(target)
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
        if (Files.exists(target) && !MacAppFiles.isManagedDesktopFile(target)) {
            return AppLauncherInstall.Skipped("left existing user launcher untouched at $target")
        }
        Files.createDirectories(target.parent)
        Files.writeString(target, LauncherTemplates.linuxDesktopEntry(spliceBin()))
        return AppLauncherInstall.Installed(target)
    }

    private fun installMacApp(): AppLauncherInstall {
        val appDir = LauncherPaths.preferredMacAppPath(env, macSystemAppsDir)
        val contents = appDir.resolve(MAC_CONTENTS)
        val marker = contents.resolve(MAC_MANAGED_MARKER)
        if (Files.exists(appDir, LinkOption.NOFOLLOW_LINKS) && !Files.exists(marker)) {
            return AppLauncherInstall.Skipped("left existing user app untouched at $appDir")
        }
        val macOsDir = contents.resolve("MacOS")
        val resourcesDir = contents.resolve("Resources")
        Files.createDirectories(macOsDir)
        Files.createDirectories(resourcesDir)
        val hasIcon = MacAppFiles.copyMacIconIfPresent(env, resourcesDir)
        Files.writeString(contents.resolve("Info.plist"), LauncherTemplates.macInfoPlist(hasIcon))
        val launcher = macOsDir.resolve(SIDE_BY_SIDE_DIR_NAME)
        LauncherTemplates.writeMacLauncher(launcher, LauncherTemplates.macExecScript(spliceBin(), javaBin))
        Files.writeString(marker, "managed by splice\n")
        MacAppFiles.removeDuplicateManagedUserApp(appDir, LauncherPaths.userMacAppPath(env))
        return AppLauncherInstall.Installed(appDir)
    }
}

private object MacAppFiles {
    fun isManagedDesktopFile(file: Path): Boolean =
        Cancellables.runCatchingBestEffort { Files.readString(file).contains(MANAGED_COMMENT) }
            .onFailure { failure -> HandledFailures.record("desktop.launchers.read_desktop_file", failure) }
            .getOrDefault(false)

    fun removeLinuxDesktop(target: Path): Boolean =
        Files.isRegularFile(target) && isManagedDesktopFile(target) && Files.deleteIfExists(target)

    fun copyMacIconIfPresent(env: EnvReader, resourcesDir: Path): Boolean {
        val source = listOf(
            Path.of("/Applications/Claude.app/Contents/Resources/electron.icns"),
            UserHome.dir(env).resolve("Applications/Claude.app/Contents/Resources/electron.icns"),
        ).firstOrNull { Files.isRegularFile(it) } ?: return false
        return Cancellables.runCatchingBestEffort {
            Files.copy(source, resourcesDir.resolve("electron.icns"), StandardCopyOption.REPLACE_EXISTING)
            true
        }.onFailure { failure ->
            HandledFailures.record("desktop.launchers.copy_mac_icon", failure)
        }.getOrDefault(false)
    }

    fun isManagedMacApp(appDir: Path): Boolean =
        Files.isDirectory(appDir) && Files.exists(appDir.resolve(MAC_CONTENTS).resolve(MAC_MANAGED_MARKER))

    fun removeManagedMacApps(candidates: List<Path>): List<Path> =
        candidates.filter { appDir -> isManagedMacApp(appDir) && deleteMacAppTree(appDir) }

    fun removeDuplicateManagedUserApp(installedApp: Path, userApp: Path): Boolean {
        if (!isManagedMacApp(userApp) || isSameLocation(installedApp, userApp)) return false
        return deleteMacAppTree(userApp)
    }

    fun isSameLocation(first: Path, second: Path): Boolean {
        val normFirst = first.toAbsolutePath().normalize()
        val normSecond = second.toAbsolutePath().normalize()
        if (normFirst == normSecond) return true
        if (!Files.exists(normFirst) || !Files.exists(normSecond)) return false
        return Cancellables.runCatchingBestEffort { Files.isSameFile(normFirst, normSecond) }
            .onFailure { failure -> HandledFailures.record("desktop.launchers.same_file", failure) }
            .getOrDefault(true)
    }

    private fun deleteMacAppTree(appDir: Path): Boolean = Cancellables.runCatchingBestEffort {
        Files.walk(appDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
        true
    }.onFailure { failure ->
        HandledFailures.record("desktop.launchers.remove_mac_app", failure)
    }.getOrDefault(false)
}

private object LauncherPaths {
    fun linuxDesktopEntryPath(env: EnvReader): Path {
        val dataHome = env(XDG_DATA_HOME)?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: UserHome.dir(env).resolve(".local").resolve("share")
        return dataHome.resolve("applications").resolve(SIDE_BY_SIDE_DESKTOP_FILE)
    }

    fun configuredMacAppsDir(env: EnvReader): Path? {
        val override = System.getProperty(MAC_APPS_DIR_PROPERTY)?.takeIf(String::isNotBlank)
            ?: env(MAC_APPS_DIR_ENV)?.takeIf(String::isNotBlank)
        if (override != null) return Path.of(override)
        return if (isRealMacUserHome(env)) Path.of(MAC_SYSTEM_APPS) else null
    }

    fun canWriteSystemApps(systemAppsDir: Path?): Boolean =
        systemAppsDir != null && Files.isDirectory(systemAppsDir) && Files.isWritable(systemAppsDir)

    fun canMigrateToSystemApps(sysApp: Path?, userApp: Path, systemAppsDir: Path?): Boolean {
        if (sysApp == null || !canWriteSystemApps(systemAppsDir)) return false
        return !MacAppFiles.isSameLocation(sysApp, userApp) && !Files.exists(sysApp, LinkOption.NOFOLLOW_LINKS)
    }

    fun systemMacAppPath(systemAppsDir: Path?): Path? = systemAppsDir?.resolve("$SIDE_BY_SIDE_APP_NAME.app")

    fun userMacAppPath(env: EnvReader): Path =
        UserHome.dir(env).resolve("Applications").resolve("$SIDE_BY_SIDE_APP_NAME.app")

    fun preferredMacAppPath(env: EnvReader, systemAppsDir: Path?): Path =
        if (canWriteSystemApps(systemAppsDir)) {
            requireNotNull(systemMacAppPath(systemAppsDir))
        } else {
            userMacAppPath(env)
        }

    fun macCandidates(env: EnvReader, systemAppsDir: Path?): List<Path> =
        listOfNotNull(systemMacAppPath(systemAppsDir), userMacAppPath(env))
            .distinctBy { it.toAbsolutePath().normalize() }

    fun installedMacAppPath(env: EnvReader, systemAppsDir: Path?): Path? =
        macCandidates(env, systemAppsDir).firstOrNull { Files.isDirectory(it) }

    /** Positive allowlist: defaults to `/Applications` only for a real single-level macOS user home with no
     *  redirected HOME or temp-directory Splice overrides, so tests and CLI sandboxes never touch `/Applications`. */
    private fun isRealMacUserHome(env: EnvReader): Boolean {
        val home = UserHome.dir(env).toAbsolutePath().normalize()
        val processHome = UserHome.processDir(EnvReader { null }).toAbsolutePath().normalize()
        if (home != processHome || hasTempOverride(env)) return false
        val realHome = realPathOrSelf(home)
        return isDirectMacUserHome(realHome) && !isUnderTempRoot(home) && !isUnderTempRoot(realHome)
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

private object LauncherTemplates {
    fun linuxDesktopEntry(spliceBin: Path): String = buildString {
        appendLine("[Desktop Entry]")
        appendLine(MANAGED_COMMENT)
        appendLine("Name=$SIDE_BY_SIDE_APP_NAME")
        appendLine("Comment=Claude Desktop on Splice's gateway, every model")
        appendLine("Exec=$spliceBin launch claude-desktop %U")
        appendLine("Icon=claude-desktop")
        appendLine("Type=Application")
        appendLine("StartupNotify=true")
        appendLine("StartupWMClass=$SIDE_BY_SIDE_WM_CLASS")
        appendLine("SingleMainWindow=true")
        appendLine("Categories=Utility;Development;")
    }

    fun currentJavaBin(): Path? =
        ProcessHandle.current().info().command().orElse(null)?.let(Path::of)
            ?: System.getProperty("java.home")?.takeIf(String::isNotBlank)?.let { Path.of(it, "bin", "java") }

    fun readTextOrNull(file: Path): String? =
        Cancellables.runCatchingBestEffort { if (Files.isRegularFile(file)) Files.readString(file) else null }
            .onFailure { HandledFailures.record("desktop.launchers.read_file", it) }
            .getOrNull()

    fun rewriteMacScriptIfChanged(appDir: Path, wanted: String): Boolean {
        val launcher = appDir.resolve(MAC_CONTENTS).resolve("MacOS").resolve(SIDE_BY_SIDE_DIR_NAME)
        if (readTextOrNull(launcher) == wanted) return false
        Files.createDirectories(launcher.parent)
        writeMacLauncher(launcher, wanted)
        return true
    }

    fun writeMacLauncher(launcher: Path, content: String) {
        Files.writeString(launcher, content)
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(launcher, EXEC_PERMS) },
            "desktop.launchers.set_exec_perms",
        )
    }

    fun macExecScript(spliceBin: Path, javaBin: Path? = currentJavaBin()): String {
        val bin = spliceBin.toString().replace("'", "'\\''")
        val java = javaBin?.toAbsolutePath()?.toString()?.replace("'", "'\\''")
        return buildString {
            appendLine("#!/bin/sh")
            appendLine(MANAGED_COMMENT)
            // macOS LaunchServices starts .app bundles with a minimal PATH (/usr/bin:/bin:/usr/sbin:/sbin), which
            // omits Homebrew Java and ~/.local/bin.
            appendLine(MAC_LAUNCH_PATH_LINE)
            appendLine("export PATH")
            if (java != null) {
                appendLine("if [ -z \"\${SPLICE_JAVA:-}\" ] && [ -x '$java' ]; then")
                appendLine("  SPLICE_JAVA='$java'")
                appendLine("  export SPLICE_JAVA")
                appendLine("fi")
            }
            appendLine("exec '$bin' launch claude-desktop \"\$@\"")
        }
    }

    fun macInfoPlist(hasIcon: Boolean): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine(PLIST_DOCTYPE)
        appendLine("""<plist version="1.0">""")
        appendLine("<dict>")
        appendLine("  <key>CFBundleName</key><string>$SIDE_BY_SIDE_APP_NAME</string>")
        appendLine("  <key>CFBundleDisplayName</key><string>$SIDE_BY_SIDE_APP_NAME</string>")
        appendLine("  <key>CFBundleIdentifier</key><string>$SIDE_BY_SIDE_WM_CLASS</string>")
        appendLine("  <key>CFBundleExecutable</key><string>$SIDE_BY_SIDE_DIR_NAME</string>")
        appendLine("  <key>CFBundlePackageType</key><string>APPL</string>")
        appendLine("  <key>CFBundleVersion</key><string>1.0</string>")
        if (hasIcon) appendLine("  <key>CFBundleIconFile</key><string>electron.icns</string>")
        appendLine("</dict>")
        appendLine("</plist>")
    }
}

private const val PLIST_DOCTYPE =
    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
        "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
private const val XDG_DATA_HOME = "XDG_DATA_HOME"
private const val MANAGED_COMMENT = "# Managed by splice"
private const val MAC_CONTENTS = "Contents"
private const val MAC_MANAGED_MARKER = ".splice-managed"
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
private const val MAC_LAUNCH_PATH_LINE =
    "PATH=\"\$HOME/.local/bin:/opt/homebrew/opt/openjdk@21/bin:/opt/homebrew/opt/openjdk/bin:" +
        "/opt/homebrew/bin:/usr/local/opt/openjdk@21/bin:/usr/local/opt/openjdk/bin:" +
        "/usr/local/bin:\${PATH:-/usr/bin:/bin:/usr/sbin:/sbin}\""
private val EXEC_PERMS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_EXECUTE,
)
