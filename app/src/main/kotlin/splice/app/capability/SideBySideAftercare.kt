// Side-by-side `claude-splice` CLI and `Claude (Splice)` OS desktop launcher aftercare step, extracted from
// CapabilityAftercare so each capability step stays small and cohesive.
package splice.app.capability

import splice.app.desktop.setup.AppLauncherInstall
import splice.app.desktop.setup.AppLauncherRefresh
import splice.app.desktop.setup.DesktopMode
import splice.app.desktop.setup.SideBySideLaunchers
import splice.core.config.InstallPaths
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.launch.install.InstallCommand
import splice.launch.install.SideBySideCliResult
import splice.lifecycle.seatd.SeatdCompanion
import java.nio.file.Path

internal class SideBySideAftercare(
    private val env: EnvReader,
    private val seatd: SeatdCompanion,
    private val osName: String,
) {
    private val quiet = TerminalOutput { }

    fun run(auto: Boolean): List<String> {
        val cliLines = ensureSideBySideCli(auto)
        val launchers = SideBySideLaunchers(env, osName)
        val refresh = Cancellables.runCatchingBestEffort { launchers.refreshManaged() }
            .onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher", it) }
            .getOrElse { AppLauncherRefresh.Skipped(SafeFailureText.render(it)) }
        val macNeedsInstall = osName.startsWith("Mac", ignoreCase = true) && refresh is AppLauncherRefresh.Absent
        val desktop = if (!auto || macNeedsInstall) probeDesktop() else null
        val (appLines, launcherInstalled) = appOutcome(refresh, macNeedsInstall, launchers, desktop)
        return cliLines + appLines + listOfNotNull(desktopSummaryLine(auto, desktop, launcherInstalled))
    }

    private fun appOutcome(
        refresh: AppLauncherRefresh,
        macNeedsInstall: Boolean,
        launchers: SideBySideLaunchers,
        desktop: DesktopFacts?,
    ): Pair<List<String>, Boolean> = when (refresh) {
        is AppLauncherRefresh.Refreshed -> listOf("refreshed Claude (Splice) launcher at ${refresh.path}") to true
        is AppLauncherRefresh.Current -> emptyList<String>() to true
        is AppLauncherRefresh.Fallback ->
            listOf("kept Claude (Splice) launcher at ${refresh.path} (${refresh.reason})") to true
        is AppLauncherRefresh.Skipped -> listOf(
            "could not refresh Claude (Splice) launcher (${refresh.reason}); use `splice launch claude-desktop`",
        ) to false
        AppLauncherRefresh.Absent -> if (macNeedsInstall) {
            installMacLauncherIfActive(launchers, desktop)
        } else {
            emptyList<String>() to false
        }
    }

    private fun ensureSideBySideCli(auto: Boolean): List<String> {
        val installer = InstallCommand(quiet, quiet)
        val retired = Cancellables.runCatchingBestEffort {
            installer.isCommandRetired(CLAUDE_SPLICE_COMMAND, env)
        }.onFailure { HandledFailures.record("capability.aftercare.side_by_side_retired", it) }.getOrDefault(false)
        if (retired) return emptyList()
        val attempt = Cancellables.runCatchingBestEffort { installer.ensureSideBySideCli(env) }
            .onFailure { HandledFailures.record("capability.aftercare.side_by_side_cli", it) }
        val result = attempt.getOrElse { failure ->
            return listOf(
                "could not link $CLAUDE_SPLICE_COMMAND (${SafeFailureText.render(failure)}); " +
                    "use `splice launch claude`",
            )
        }
        return when (result) {
            is SideBySideCliResult.Linked -> listOf(cliSummaryLine(result.link))
            SideBySideCliResult.Current -> if (auto) {
                emptyList()
            } else {
                listOf(cliSummaryLine(InstallPaths(envReader = env).binDir.resolve(CLAUDE_SPLICE_COMMAND)))
            }
            is SideBySideCliResult.SkippedForeign -> if (auto) {
                emptyList()
            } else {
                listOf("left foreign $CLAUDE_SPLICE_COMMAND alone (${result.reason}); use `splice launch claude`")
            }
            is SideBySideCliResult.Failed -> listOf(
                "could not link $CLAUDE_SPLICE_COMMAND (${result.reason}); use `splice launch claude`",
            )
        }
    }

    private fun cliSummaryLine(link: Path): String =
        "$CLAUDE_SPLICE_COMMAND is installed ($link): runs Claude Code on Splice's gateway with your existing " +
            "settings, MCPs, skills, and projects while leaving your default claude, ~/.claude/settings.json, " +
            "~/.claude.json, and personal skills untouched."

    private fun desktopSummaryLine(auto: Boolean, desktop: DesktopFacts?, launcherInstalled: Boolean): String? {
        if (auto || desktop?.program == null) return null
        val appLabel = if (osName.startsWith("Mac", ignoreCase = true)) {
            "Claude (Splice) in Applications"
        } else {
            "Claude (Splice)"
        }
        return if (launcherInstalled) {
            "$appLabel (or `splice launch claude-desktop`) runs Claude Desktop on Splice beside your own " +
                "(`splice desktop on` puts your regular Desktop on Splice instead)."
        } else {
            "`splice launch claude-desktop` runs Claude Desktop on Splice beside your own (`splice setup --update` " +
                "adds $appLabel; `splice desktop on` puts your regular Desktop on Splice instead)."
        }
    }

    private fun probeDesktop(): DesktopFacts? = Cancellables.runCatchingBestEffort {
        CapabilityLook(env, osName = osName, seatd = seatd).read().desktop
    }.onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher_probe", it) }.getOrNull()

    private fun installMacLauncherIfActive(
        launchers: SideBySideLaunchers,
        desktop: DesktopFacts?,
    ): Pair<List<String>, Boolean> {
        val activeOnMac = desktop != null &&
            desktop.program != null &&
            desktop.mode in setOf(DesktopMode.APP, DesktopMode.SIDE_BY_SIDE)
        if (!activeOnMac) return emptyList<String>() to false
        val installed = Cancellables.runCatchingBestEffort { launchers.installDesktopApp() }
            .onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher_install", it) }
            .getOrElse { failure ->
                val msg = "could not install Claude (Splice) launcher (${SafeFailureText.render(failure)})"
                return listOf(msg) to false
            }
        return when (installed) {
            is AppLauncherInstall.Installed -> listOf("installed Claude (Splice) launcher at ${installed.path}") to true
            is AppLauncherInstall.Skipped -> listOf(
                "could not install Claude (Splice) launcher (${installed.reason}); use `splice launch claude-desktop`",
            ) to false
        }
    }
}
