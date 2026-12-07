// NEW: post-enable macOS Applications launcher helper kept outside DesktopOnRecovery so recovery stays focused.
package splice.app.desktop.setup

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures

internal object MacDesktopLauncher {
    /** Installs or refreshes/migrates `Claude (Splice).app` on macOS after `splice desktop on` succeeds, reporting
     *  the actual destination or refusal (and falling back to `~/Applications` when `/Applications` is unusable). */
    fun ensure(
        env: EnvReader,
        out: TerminalOutput,
        osName: String = System.getProperty("os.name").orEmpty(),
    ) {
        if (!osName.startsWith("Mac", ignoreCase = true)) return
        val launchers = SideBySideLaunchers(env, osName)
        Cancellables.runCatchingBestEffort {
            when (val refresh = launchers.refreshManaged()) {
                is AppLauncherRefresh.Refreshed -> out.line("Refreshed Claude (Splice) launcher at ${refresh.path}.")
                is AppLauncherRefresh.Current -> Unit
                is AppLauncherRefresh.Fallback ->
                    out.line("Kept Claude (Splice) launcher at ${refresh.path} (${refresh.reason}).")
                is AppLauncherRefresh.Skipped -> out.line("Skipped Claude (Splice) launcher: ${refresh.reason}.")
                AppLauncherRefresh.Absent -> when (val res = launchers.installDesktopApp()) {
                    is AppLauncherInstall.Installed -> out.line("Installed Claude (Splice) launcher at ${res.path}.")
                    is AppLauncherInstall.Skipped -> out.line("Skipped Claude (Splice) launcher: ${res.reason}.")
                }
            }
        }.onFailure { HandledFailures.record("desktop.on.mac_launcher", it) }
    }
}
