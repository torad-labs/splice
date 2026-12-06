// NEW: post-enable macOS Applications launcher helper kept outside DesktopOnRecovery so recovery stays focused.
package splice.app.desktop.setup

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures

internal object MacDesktopLauncher {
    /** Installs or refreshes/migrates `Claude (Splice).app` on macOS after `splice desktop on` succeeds. */
    fun ensure(
        env: EnvReader,
        out: TerminalOutput,
        osName: String = System.getProperty("os.name").orEmpty(),
    ) {
        if (!osName.startsWith("Mac", ignoreCase = true)) return
        val launchers = SideBySideLaunchers(env, osName)
        Cancellables.runCatchingBestEffort {
            if (launchers.isInstalled()) {
                launchers.refreshIfManaged()?.let { out.line("Refreshed Claude (Splice) launcher at $it.") }
            } else {
                when (val res = launchers.installDesktopApp()) {
                    is AppLauncherInstall.Installed -> out.line("Installed Claude (Splice) launcher at ${res.path}.")
                    is AppLauncherInstall.Skipped -> Unit
                }
            }
        }.onFailure { HandledFailures.record("desktop.on.mac_launcher", it) }
    }
}
