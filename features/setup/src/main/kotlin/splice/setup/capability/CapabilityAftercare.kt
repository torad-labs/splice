// NEW: what `splice upgrade --aftercare` runs on this executable (UpgradeAftercare): the maintenance an install that
// predates the release needs, laid again each upgrade since each step only writes what differs, and the list of what
// the install has not set up yet (CapabilityGaps), which only an interactive upgrade prints.
package splice.setup.capability

import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.desktop.mcp.AgyAutoSyncEligibility
import splice.desktop.seatd.SeatdAdvice
import splice.launch.install.GeminiShim
import splice.launch.install.GeminiShimLaid
import splice.launch.install.InstallCommand
import splice.launch.plugin.PluginLayResult
import splice.launch.plugin.SplicePlugin
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.upgrade.aftercare.AftercareGaps
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.lifecycle.upgrade.aftercare.UpgradeAftercare
import splice.setup.mcp.sync.McpHarnessSync
import splice.storage.mcp.McpUserRegistry
import splice.topology.TopologyStatePaths

/** [hub] lays the MCP hub's units and `mcp-front.env` again where they differ (InstallWiring.refreshHub), handed in by
 *  the wiring that owns the units. */
public class CapabilityAftercare(
    private val env: EnvReader,
    private val hub: AftercareStep,
    private val seatd: SeatdCompanion = SeatdInstaller(env),
    private val osName: String = System.getProperty("os.name").orEmpty(),
) {
    private val quiet = TerminalOutput { }

    public fun aftercare(output: TerminalOutput, includeSeatd: Boolean = true): UpgradeAftercare = UpgradeAftercare(
        output,
        buildList {
            if (includeSeatd) add(AftercareStep(::refreshSeatd))
            add(AftercareStep { shim() })
            add(AftercareStep { plugin() })
            add(AftercareStep(SideBySideAftercare(env, seatd, osName)::run))
            add(AftercareStep(::syncAgyMcp))
            add(hub)
        },
        AftercareGaps { gaps().afterUpgrade().map { it.text } },
    )

    /** The gaps of this machine as it is now. */
    private fun gaps(): CapabilityGaps =
        CapabilityGaps(CapabilityLook(env, osName = osName, seatd = seatd).read(askSeatd = true), claudeWrapped())

    /** This runs in the activated jar, where the installer resolves that release's own pin and URL. */
    private fun refreshSeatd(auto: Boolean): List<String> {
        val result = SeatdRefresh(env, seatd).run() ?: return emptyList()
        if (!auto) return SeatdAdvice.lines(result)
        // The daemon's updater is quiet about a clean refresh, never about what failed, left cleanup debris or
        // needs the person: nothing else says the old seatd stayed, names undeleted staging/rollback directories or
        // says a running daemon has to be restarted.
        return when (result) {
            is SeatdInstaller.Result.AlreadyInstalled -> emptyList()
            is SeatdInstaller.Result.Installed -> listOfNotNull(result.daemonNotice, result.cleanupNotice)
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
