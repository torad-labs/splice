// NEW: what `splice upgrade --aftercare` runs on this executable (UpgradeAftercare): the maintenance an install that
// predates the release needs, laid again each upgrade since each step only writes what differs, and the list of what
// the install has not set up yet (CapabilityGaps), which only an interactive upgrade prints.
package splice.app.capability

import splice.app.desktop.setup.AppLauncherInstall
import splice.app.desktop.setup.DesktopMode
import splice.app.desktop.setup.SideBySideLaunchers
import splice.app.mcp.McpHarnessSync
import splice.app.mcp.agy.AgyAutoSyncEligibility
import splice.app.plugin.PluginLayResult
import splice.app.plugin.SplicePlugin
import splice.app.seatd.SeatdAdvice
import splice.core.config.InstallPaths
import splice.core.config.UserHome
import splice.core.mcp.McpUserRegistry
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.launch.install.GeminiShim
import splice.launch.install.GeminiShimLaid
import splice.launch.install.InstallCommand
import splice.launch.install.SideBySideCliResult
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.upgrade.aftercare.AftercareGaps
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.lifecycle.upgrade.aftercare.UpgradeAftercare
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** [hub] lays the MCP hub's units and `mcp-front.env` again where they differ (InstallWiring.refreshHub), handed in by
 *  the wiring that owns the units. */
internal class CapabilityAftercare(
    private val env: EnvReader,
    private val hub: AftercareStep,
    private val seatd: SeatdCompanion = SeatdInstaller(env),
    private val osName: String = System.getProperty("os.name").orEmpty(),
) {
    private val quiet = TerminalOutput { }

    fun aftercare(output: TerminalOutput): UpgradeAftercare = UpgradeAftercare(
        output,
        listOf(
            AftercareStep(::refreshSeatd),
            AftercareStep { shim() },
            AftercareStep { plugin() },
            AftercareStep(::sideBySideLauncher),
            AftercareStep(::syncAgyMcp),
            hub,
        ),
        AftercareGaps { gaps().afterUpgrade().map { it.text } },
    )

    /** The gaps of this machine as it is now. */
    private fun gaps(): CapabilityGaps =
        CapabilityGaps(CapabilityLook(env, osName = osName, seatd = seatd).read(), claudeWrapped())

    /** This runs in the activated jar, where the installer resolves that release's own pin and URL. */
    private fun refreshSeatd(auto: Boolean): List<String> {
        val result = SeatdRefresh(env, seatd).run() ?: return emptyList()
        if (!auto) return SeatdAdvice.lines(result)
        // The daemon's updater is quiet about a clean refresh, never about what failed or left cleanup debris:
        // nothing else says the old seatd stayed or names undeleted staging/rollback directories.
        return when (result) {
            is SeatdInstaller.Result.AlreadyInstalled -> emptyList()
            is SeatdInstaller.Result.Installed -> listOfNotNull(result.cleanupNotice)
            is SeatdInstaller.Result.Failed -> SeatdAdvice.lines(result)
        }
    }

    /** The Antigravity shim install.sh lays (step 4a'), laid where it is missing or stale. */
    private fun shim(): List<String> = when (val laid = GeminiShim(env).lay()) {
        GeminiShimLaid.Current -> emptyList()
        is GeminiShimLaid.Written -> listOf("laid the Antigravity shim Claude Desktop runs for agy at ${laid.path}")
        is GeminiShimLaid.Failed -> listOf("could not lay the Antigravity shim (${laid.why})")
    }

    /** The bundled Splice plugin and standalone skills, refreshed where missing or stale. */
    private fun plugin(): List<String> = SplicePlugin().layDefaults(env).all().mapNotNull { laid ->
        when (laid) {
            is PluginLayResult.Written -> "installed Splice plugin files at ${laid.dir}"
            is PluginLayResult.Failed -> "could not install Splice plugin files at ${laid.dir} (${laid.why})"
            is PluginLayResult.Current, is PluginLayResult.SkippedUserOwned -> null
        }
    }

    /** Refreshes or migrates an already-installed Splice-managed Claude (Splice) OS launcher so macOS LaunchServices
     *  keeps a working Java/PATH after upgrades, installs it on macOS when Desktop support is already active, and
     *  ensures the default side-by-side `claude-splice` CLI link is present without touching `~/.claude`. */
    private fun sideBySideLauncher(auto: Boolean): List<String> {
        val cliLines = ensureSideBySideCli(auto)
        val launchers = SideBySideLaunchers(env, osName)
        val refreshed = Cancellables.runCatchingBestEffort { launchers.refreshIfManaged() }
            .onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher", it) }
            .getOrNull()
        val macNeedsInstall = osName.startsWith("Mac", ignoreCase = true) && !launchers.isInstalled()
        val desktop = if (!auto || macNeedsInstall) probeDesktop() else null
        val appLines = when {
            refreshed != null -> listOf("refreshed Claude (Splice) launcher at $refreshed")
            macNeedsInstall -> installMacLauncherIfActive(launchers, desktop)
            else -> emptyList()
        }
        val launcherInstalled = appLines.isNotEmpty() || launchers.isInstalled()
        return cliLines + appLines + listOfNotNull(desktopSummaryLine(auto, desktop, launcherInstalled))
    }

    private fun ensureSideBySideCli(auto: Boolean): List<String> {
        val result = Cancellables.runCatchingBestEffort {
            InstallCommand(quiet, quiet).ensureSideBySideCli(env)
        }.onFailure { HandledFailures.record("capability.aftercare.side_by_side_cli", it) }.getOrNull()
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
            is SideBySideCliResult.Failed, null -> emptyList()
        }
    }

    private fun cliSummaryLine(link: Path): String =
        "$CLAUDE_SPLICE_COMMAND is installed ($link): runs Claude Code on Splice's gateway with your existing " +
            "settings, MCPs, skills, and projects while leaving your default claude and its Anthropic login untouched."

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

    private fun installMacLauncherIfActive(launchers: SideBySideLaunchers, desktop: DesktopFacts?): List<String> {
        val activeOnMac = desktop != null &&
            desktop.program != null &&
            desktop.mode in setOf(DesktopMode.APP, DesktopMode.SIDE_BY_SIDE)
        val installed = if (activeOnMac) {
            Cancellables.runCatchingBestEffort { launchers.installDesktopApp() }
                .onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher_install", it) }
                .getOrNull()
        } else {
            null
        }
        return if (installed is AppLauncherInstall.Installed) {
            listOf("installed Claude (Splice) launcher at ${installed.path}")
        } else {
            emptyList()
        }
    }

    /** Syncs Antigravity (`agy`) MCP servers when `agy` is installed and implicitly or explicitly connected. */
    private fun syncAgyMcp(auto: Boolean): List<String> {
        val home = UserHome.dir(env)
        val paths = TopologyStatePaths(env).current()
        val registered = McpUserRegistry(paths).read().harnesses
        if (!AgyAutoSyncEligibility(home, paths, env).shouldSyncAgy(registered)) return emptyList()
        val result = Cancellables.runCatchingBestEffort { McpHarnessSync(home, paths, env).syncAgyNow() }
        val outcome = result.getOrElse { failure ->
            HandledFailures.record("capability.aftercare.agy_mcp_sync", failure)
            return if (auto) {
                emptyList()
            } else {
                listOf("could not sync Antigravity (agy) MCP servers (${SafeFailureText.render(failure)})")
            }
        }
        return when {
            auto -> emptyList()
            outcome.ok && outcome.changed -> listOf("synced Antigravity (agy) MCP servers (${outcome.detail})")
            !outcome.ok -> listOf("could not sync Antigravity (agy) MCP servers (${outcome.detail})")
            else -> emptyList()
        }
    }

    /** Whether plain `claude` runs splice's launch shim: an older `splice setup` wrapped it. */
    private fun claudeWrapped(): Boolean = Cancellables.runCatchingBestEffort {
        InstallCommand(quiet, quiet).runsShim(CLAUDE_COMMAND, env)
    }.onFailure { HandledFailures.record("capability.aftercare.claude_wrapped", it) }.getOrDefault(false)
}
