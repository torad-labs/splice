// Script and plist templates for SideBySideLaunchers (Linux `.desktop` entry and macOS `.app` bundle).
package splice.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.SIDE_BY_SIDE_APP_NAME
import splice.desktop.setup.SIDE_BY_SIDE_DIR_NAME
import splice.desktop.setup.SIDE_BY_SIDE_WM_CLASS
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** One entry splice lays in the Linux applications menu: the [name] and [comment] the menu shows, what
 *  `splice launch` is given ([launch]), the [icon] by name, and the class of the [window] it opens, null where that
 *  is not known. */
internal data class LinuxMenuEntry(
    val name: String,
    val comment: String,
    val launch: String,
    val icon: String,
    val window: String?,
)

private val CLAUDE_MENU_ENTRY = LinuxMenuEntry(
    name = SIDE_BY_SIDE_APP_NAME,
    comment = "Claude Desktop on Splice's gateway, every model",
    launch = "claude-desktop %U",
    icon = "claude-desktop",
    window = SIDE_BY_SIDE_WM_CLASS,
)

internal object LauncherTemplates {
    public fun installLinuxDesktop(
        target: Path,
        spliceBin: Path,
        entry: LinuxMenuEntry = CLAUDE_MENU_ENTRY,
    ): AppLauncherInstall = try {
        val parent = target.parent
        val unsafeParent = parent == null ||
            (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !MacAppBundleFiles.isRealDir(parent))
        when {
            unsafeParent -> AppLauncherInstall.Skipped("refusing non-directory applications root for $target")
            Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !MacAppMarker.isManagedDesktopFile(target) ->
                AppLauncherInstall.Skipped("left existing user launcher untouched at $target")
            else -> createNewLinuxDesktop(target, parent, linuxDesktopEntry(spliceBin, entry))
        }
    } catch (failure: IOException) {
        HandledFailures.record("desktop.launchers.install_linux_desktop", failure)
        AppLauncherInstall.Skipped("could not write desktop launcher at $target: ${SafeFailureText.render(failure)}")
    }

    private fun createNewLinuxDesktop(target: Path, parent: Path, text: String): AppLauncherInstall {
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(parent)
        val created = MacAppStaging.writeExclusiveNewFile(target, text)
        return if (created) {
            AppLauncherInstall.Installed(target)
        } else {
            AppLauncherInstall.Skipped("left existing user launcher untouched at $target")
        }
    }

    public fun refreshLinuxDesktop(
        target: Path,
        spliceBin: Path,
        entry: LinuxMenuEntry = CLAUDE_MENU_ENTRY,
    ): AppLauncherRefresh {
        if (!MacAppMarker.isManagedDesktopFile(target)) return AppLauncherRefresh.Absent
        val wanted = linuxDesktopEntry(spliceBin, entry)
        val current = readTextOrNull(target) == wanted && MacAppPermissions.hasReadableFilePerms(target)
        if (current) return AppLauncherRefresh.Current(target)
        return when (val installed = installLinuxDesktop(target, spliceBin, entry)) {
            is AppLauncherInstall.Installed -> AppLauncherRefresh.Refreshed(installed.path)
            is AppLauncherInstall.Skipped -> AppLauncherRefresh.Skipped(installed.reason)
        }
    }

    public fun linuxDesktopEntry(spliceBin: Path, entry: LinuxMenuEntry = CLAUDE_MENU_ENTRY): String = buildString {
        appendLine("[Desktop Entry]")
        appendLine(BUNDLE_MANAGED_COMMENT)
        appendLine("Name=${entry.name}")
        appendLine("Comment=${entry.comment}")
        appendLine("Exec=${desktopExecArg(spliceBin.toString())} launch ${entry.launch}")
        appendLine("Icon=${entry.icon}")
        appendLine("Type=Application")
        // Only an entry that knows its window's class says so: a class no window carries leaves a desktop waiting
        // for a start it never sees.
        if (entry.window != null) {
            appendLine("StartupNotify=true")
            appendLine("StartupWMClass=${entry.window}")
            appendLine("SingleMainWindow=true")
        }
        appendLine("Categories=Utility;Development;")
    }

    /** Quotes a Freedesktop Desktop Entry Exec argument only when it carries characters that require quoting. */
    private fun desktopExecArg(arg: String): String {
        val pctSafe = arg.replace("%", "%%")
        if (pctSafe.none { it in DESKTOP_EXEC_QUOTE_CHARS }) return pctSafe
        return buildString {
            append('"')
            for (ch in pctSafe) {
                if (ch in DESKTOP_EXEC_ESCAPE_CHARS) append('\\')
                append(ch)
            }
            append('"')
        }
    }

    public fun currentJavaBin(): Path? =
        ProcessHandle.current().info().command().orElse(null)?.let(Path::of)
            ?: System.getProperty("java.home")?.takeIf(String::isNotBlank)?.let { Path.of(it, "bin", "java") }

    public fun readTextOrNull(file: Path): String? =
        Cancellables.runCatchingBestEffort {
            if (MacAppBundleFiles.isRealFile(file)) Files.readString(file) else null
        }.onFailure { HandledFailures.record("desktop.launchers.read_file", it) }.getOrNull()

    public fun rewriteMacScriptIfChanged(appDir: Path, wanted: String): Boolean {
        if (!MacAppBundleFiles.hasSafeBundleLayout(appDir)) return false
        val launcher = appDir.resolve(BUNDLE_CONTENTS).resolve("MacOS").resolve(SIDE_BY_SIDE_DIR_NAME)
        if (readTextOrNull(launcher) == wanted) return false
        Files.createDirectories(launcher.parent)
        MacAppStaging.writeStagedFile(launcher, wanted, executable = true)
        return true
    }

    public fun macExecScript(systemScope: Boolean, spliceBin: Path, javaBin: Path? = currentJavaBin()): String =
        if (systemScope) macSystemExecScript() else macUserExecScript(spliceBin, javaBin)

    /** Account-neutral launcher for shared `/Applications/Claude (Splice).app`: never embeds any installing user's
     *  `$HOME`, `splice`, or private Java paths; resolves everything dynamically for the invoking account. */
    private fun macSystemExecScript(): String = buildString {
        appendLine("#!/bin/sh")
        appendLine(BUNDLE_MANAGED_COMMENT)
        appendLine(MAC_LAUNCH_PATH_LINE)
        appendLine("export PATH")
        appendLine(MAC_DYNAMIC_JAVA_BLOCK)
        appendLine("_bin=\"\"")
        appendLine(
            "for _c in \"\${SPLICE_BIN_DIR:-\$HOME/.local/bin}/splice\" \"\$HOME/.local/bin/splice\" " +
                "/opt/homebrew/bin/splice /usr/local/bin/splice; do",
        )
        appendLine("  if [ -x \"\$_c\" ]; then _bin=\"\$_c\"; break; fi")
        appendLine("done")
        appendLine("if [ -z \"\$_bin\" ]; then _bin=\"\$(command -v splice 2>/dev/null || true)\"; fi")
        appendLine("if [ -z \"\$_bin\" ]; then")
        appendLine("  echo \"splice: 'splice' not found for \$HOME (install Splice for this account first)\" >&2")
        appendLine("  exit 127")
        appendLine("fi")
        appendLine("exec \"\$_bin\" launch claude-desktop \"\$@\"")
    }

    /** Per-user launcher for `~/Applications/Claude (Splice).app`: lives inside the user's own home, so it may fall
     *  back to the user's recorded `splice` and `java` binaries when LaunchServices omits PATH entries. */
    private fun macUserExecScript(spliceBin: Path, javaBin: Path?): String {
        val bin = spliceBin.toString().replace("'", "'\\''")
        val java = javaBin?.toAbsolutePath()?.toString()?.replace("'", "'\\''")
        return buildString {
            appendLine("#!/bin/sh")
            appendLine(BUNDLE_MANAGED_COMMENT)
            appendLine(MAC_LAUNCH_PATH_LINE)
            appendLine("export PATH")
            if (java != null) {
                appendLine("if [ -z \"\${SPLICE_JAVA:-}\" ] && [ -x '$java' ]; then")
                appendLine("  SPLICE_JAVA='$java'")
                appendLine("  export SPLICE_JAVA")
                appendLine("fi")
            }
            appendLine(MAC_DYNAMIC_JAVA_BLOCK)
            appendLine("exec '$bin' launch claude-desktop \"\$@\"")
        }
    }

    public fun macInfoPlist(hasIcon: Boolean): String = buildString {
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

private const val DESKTOP_EXEC_QUOTE_CHARS = " \t\n\"'\\><~|&;\$*?()#`="
private const val DESKTOP_EXEC_ESCAPE_CHARS = "\"`\$\\"
private const val PLIST_DOCTYPE =
    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
        "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
private const val MAC_LAUNCH_PATH_LINE =
    "PATH=\"\${SPLICE_BIN_DIR:-\$HOME/.local/bin}:\$HOME/.local/bin:/opt/homebrew/opt/openjdk@21/bin:" +
        "/opt/homebrew/opt/openjdk/bin:/opt/homebrew/bin:/usr/local/opt/openjdk@21/bin:" +
        "/usr/local/opt/openjdk/bin:/usr/local/bin:\${PATH:-/usr/bin:/bin:/usr/sbin:/sbin}\""
private const val MAC_DYNAMIC_JAVA_BLOCK =
    "if [ -z \"\${SPLICE_JAVA:-}\" ]; then\n" +
        "  for _j in \"\${SPLICE_SHARE_DIR:-\$HOME/.local/share/splice}/java\" " +
        "/opt/homebrew/opt/openjdk@21/bin/java /opt/homebrew/opt/openjdk/bin/java " +
        "/usr/local/opt/openjdk@21/bin/java /usr/local/opt/openjdk/bin/java " +
        "\"\$HOME/.local/share/mise/shims/java\" \"\$HOME/.sdkman/candidates/java/current/bin/java\"; do\n" +
        "    if [ -x \"\$_j\" ]; then SPLICE_JAVA=\"\$_j\"; export SPLICE_JAVA; break; fi\n" +
        "  done\n" +
        "fi\n" +
        "if [ -z \"\${SPLICE_JAVA:-}\" ] && [ -x /usr/libexec/java_home ]; then\n" +
        "  _jh=\"\$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)\"\n" +
        "  if [ -n \"\$_jh\" ] && [ -x \"\$_jh/bin/java\" ]; then\n" +
        "    SPLICE_JAVA=\"\$_jh/bin/java\"; export SPLICE_JAVA\n" +
        "  fi\n" +
        "fi"
