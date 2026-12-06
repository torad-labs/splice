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
import splice.core.config.UserHome
import splice.core.mcp.McpUserRegistry
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.launch.install.GeminiShim
import splice.launch.install.GeminiShimLaid
import splice.launch.install.InstallCommand
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.upgrade.aftercare.AftercareGaps
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.lifecycle.upgrade.aftercare.UpgradeAftercare
import splice.topology.TopologyStatePaths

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
            AftercareStep { sideBySideLauncher() },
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
     *  keeps a working Java/PATH after upgrades, and installs it on macOS when Desktop support is already active. */
    private fun sideBySideLauncher(): List<String> {
        val launchers = SideBySideLaunchers(env, osName)
        val refreshed = Cancellables.runCatchingBestEffort { launchers.refreshIfManaged() }
            .onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher", it) }
            .getOrNull()
        return when {
            refreshed != null -> listOf("refreshed Claude (Splice) launcher at $refreshed")
            osName.startsWith("Mac", ignoreCase = true) && !launchers.isInstalled() ->
                installMacLauncherIfActive(launchers)
            else -> emptyList()
        }
    }

    private fun installMacLauncherIfActive(launchers: SideBySideLaunchers): List<String> {
        val desktop = Cancellables.runCatchingBestEffort {
            CapabilityLook(env, osName = osName, seatd = seatd).read().desktop
        }.onFailure { HandledFailures.record("capability.aftercare.side_by_side_launcher_probe", it) }.getOrNull()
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
