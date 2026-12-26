// Launch, resume and MCP share the daemon’s native login guard and client home.
package splice.app

import splice.app.daemon.DaemonMaterializer
import splice.app.launch.HookProcessExec
import splice.auth.claude.ClaudeLoginOwner
import splice.client.ClaudeConfigMaterializer
import splice.client.mcp.HostedMcpOverlay
import splice.client.mcp.McpHubFront
import splice.client.mcp.McpHubLaunch
import splice.client.mcp.McpHubLive
import splice.client.mcp.McpLaunchPlanner
import splice.client.mcp.OwnMcpLaunch
import splice.client.mcp.OwnMcpServers
import splice.client.mcp.PLUGIN_FLAG_PROVEN_VERSION
import splice.client.mcp.PluginFlagGate
import splice.client.mcp.PluginFlagHolds
import splice.client.resume.AuthHeaderFile
import splice.client.resume.MovingTrust
import splice.client.resume.ResumeAcrossHeads
import splice.client.resume.ResumeHookTarget
import splice.client.resume.TranscriptModelRewrite
import splice.client.resume.originals.CopyingOriginals
import splice.client.resume.originals.OriginalsCutoff
import splice.client.resume.originals.TranscriptOriginals
import splice.client.wrap.WrappedHead
import splice.core.listen.McpHubPort
import splice.core.mcp.McpSharing
import splice.launch.recipe.LaunchPlugins
import splice.launch.recipe.LaunchService
import splice.storage.config.TurnKey
import splice.storage.process.LaunchOwners
import java.nio.file.Path
import kotlin.time.Duration.Companion.days

internal class ControlLaunchWiring(
    /** The daemon's shared environment: its state, its settings, its management key and its log sink. */
    private val daemon: DaemonEnvironment,
    private val wrap: WrappedHead,
    /** Whether a Claude Code version holds --plugin-dir-no-mcp, asking for its check when it has no verdict yet. */
    private val pluginFlags: PluginFlagHolds,
    private val owner: ClaudeLoginOwner,
    private val own: OwnMcpServers,
) {
    // Views over [daemon], never copies: a stored copy would fix the value at construction.
    private val statePaths get() = daemon.statePaths
    private val config get() = daemon.config
    private val mgmtKey get() = daemon.mgmtKey
    private val log get() = daemon.log

    /** The daemon's one materializer: the real hook exec (V4-103), and the control port the resume hook
     *  (V4-169) calls back on with the turn key's header file — handed over as its SOURCE, written
     *  current by each install, so start() does no file I/O here. Its own member so the start()
     *  budget holds and the call stays greppable. */
    private fun materializer(home: Path, sharing: McpSharing, controlPort: Int): ClaudeConfigMaterializer =
        DaemonMaterializer.build(
            home,
            sharing.rewrite(),
            hookExec = HookProcessExec.exec,
            resumeHook = ResumeHookTarget(controlPort, AuthHeaderFile(TurnKey(mgmtKey)::headerFile)),
        )

    /** The one LaunchService, over the daemon's home: its wrap (V4-129) writes and reads the SAME
     *  home the materializer's DR-102 guard protects, so the vanilla dir wrap targets is the one
     *  the guard refuses to every other head. */
    fun service(
        sharing: McpSharing,
        controlPort: Int,
        hub: McpHubLive,
        notices: splice.launch.LaunchNotices,
        plugins: LaunchPlugins = LaunchPlugins(),
    ): LaunchService {
        val home = statePaths.homeDir
        val materializer = materializer(home, sharing, controlPort)
        val services = splice.client.mcp.McpServiceRegistry(home, statePaths.envReader, statePaths)
        val copying = CopyingOriginals { config.getConfig().keepTranscriptCopies }
        val window = OriginalsCutoff {
            System.currentTimeMillis() - config.getConfig().transcriptCopyDays.days.inWholeMilliseconds
        }
        val originals = TranscriptOriginals(statePaths, keeping = copying, cutoff = window, log = log)
        val rewriter = TranscriptModelRewrite(originals = originals)
        // the moves in flight under the daemon's own state root, where Continue on writes them and the boot sweep clears
        val moving = MovingTrust(statePaths.movingTrustDir)
        return LaunchService(
            materializer,
            envReader = statePaths.envReader,
            owners = LaunchOwners(statePaths.stateDir),
            resumeAcrossHeads = ResumeAcrossHeads(rewriter),
            wrap = wrap,
            moving = moving,
            plugins = plugins.copy(
                loginGuard = owner,
                launchNotices = notices,
                hubLaunch = buildHubLaunch(home, sharing, services, hub),
                ownMcp = OwnMcpLaunch(own, sharing, statePaths.stateDir, log),
            ),
        )
    }

    private fun buildHubLaunch(
        home: Path,
        sharing: McpSharing,
        services: splice.client.mcp.McpServiceRegistry,
        hub: McpHubLive,
    ): McpHubLaunch {
        val registry = splice.storage.mcp.McpUserRegistry(statePaths)
        return McpHubLaunch(
            McpLaunchPlanner(home, services = services, registry = registry),
            sharing,
            daemon.mcpAccess,
            McpHubFront(McpHubPort().resolve(), statePaths.stateDir.resolve("mcp-hub"), hub = hub),
            log,
            PluginFlagGate(PLUGIN_FLAG_PROVEN_VERSION, pluginFlags),
            overlay = HostedMcpOverlay(
                home,
                sharing,
                statePaths.stateDir,
                log,
                registry = registry,
                services = services,
            ),
        )
    }
}
