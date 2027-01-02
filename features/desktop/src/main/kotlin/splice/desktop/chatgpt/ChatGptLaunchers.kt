// NEW: ChatGPT (Splice) in the applications menu on Linux. `splice launch chatgpt-desktop` lays one entry,
// `ai.torad.chatgpt-splice.desktop` under `${XDG_DATA_HOME:-$HOME/.local/share}/applications`, that runs the same
// command, so the copy on the gateway can be opened from the menu beside the person's own ChatGPT.
//
// The entry is laid and removed as the Claude (Splice) one is: it carries splice's marker line, a file of that name
// a person wrote is never replaced or removed, and `splice uninstall` takes away only splice's own.
//
// It names no window class. An Electron app takes its window's class from its own desktop name, which a launch
// cannot set from outside, and no Linux install of the app was read for the name it uses. So the entry starts the
// copy; the window it opens may be grouped with the person's own ChatGPT in a dock.
package splice.desktop.chatgpt

import splice.core.util.EnvReader
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.LauncherPaths
import splice.desktop.setup.launcher.LauncherTemplates
import splice.desktop.setup.launcher.LinuxMenuEntry
import splice.desktop.setup.launcher.MacAppRetirement
import splice.storage.config.InstallPaths
import java.nio.file.Path

public class ChatGptLaunchers(private val env: EnvReader = EnvReader(System::getenv)) {
    private val spliceBin: Path get() = InstallPaths(envReader = env).binDir.resolve("splice")

    /** Where the entry is, or would be laid. */
    public fun entry(): Path = LauncherPaths.linuxDesktopEntryPath(env, CHATGPT_DESKTOP_FILE)

    /** The entry laid where there is none, and splice's own brought up to date where this release writes it
     *  differently. A file of that name a person put there stays as it is, and the answer says so. */
    public fun ensure(): AppLauncherRefresh {
        val target = entry()
        val refreshed = LauncherTemplates.refreshLinuxDesktop(target, spliceBin, CHATGPT_MENU_ENTRY)
        if (refreshed != AppLauncherRefresh.Absent) return refreshed
        return when (val laid = LauncherTemplates.installLinuxDesktop(target, spliceBin, CHATGPT_MENU_ENTRY)) {
            is AppLauncherInstall.Installed -> AppLauncherRefresh.Refreshed(laid.path)
            is AppLauncherInstall.Skipped -> AppLauncherRefresh.Skipped(laid.reason)
        }
    }

    /** Takes splice's own entry away and answers where it was; null where there was none of splice's. */
    public fun remove(): Path? = entry().takeIf(MacAppRetirement::removeLinuxDesktop)
}

private const val CHATGPT_DESKTOP_FILE = "ai.torad.chatgpt-splice.desktop"

// why: the Linux packages are named `chatgpt` and so is the program; the icon is taken to carry the same name. A
// menu shows its plain icon where no icon of that name is installed.
private val CHATGPT_MENU_ENTRY = LinuxMenuEntry(
    name = CHATGPT_SPLICE_APP_NAME,
    comment = "The ChatGPT app on Splice's gateway, in a profile of its own",
    launch = "chatgpt-desktop",
    icon = "chatgpt",
    window = null,
)
