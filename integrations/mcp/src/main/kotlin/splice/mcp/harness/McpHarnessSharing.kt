// Resolves the live Splice MCP endpoint prefix, MCP-scoped access bearer, and [McpSharing] planner
// (honoring `[daemon] mcp_hosting`, `mcp_hosting_exclude`, and `mcp_share`) for harness sync.
package splice.mcp.harness

import splice.client.mcp.McpAccessKey
import splice.client.mcp.McpServiceRegistry
import splice.core.listen.McpHubPort
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpBearer
import splice.core.mcp.McpEndpoint
import splice.core.mcp.McpServerInput
import splice.core.mcp.McpShareChoice
import splice.core.mcp.McpSharing
import splice.core.topology.DaemonConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.mcp.FileMcpRootsVerdicts
import splice.storage.mcp.McpUserRegistry
import splice.topology.HeldBack
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Builds [McpSharing] and endpoint prefixes for [McpHarnessSync]. */
public class McpHarnessSharing(
    private val paths: StatePaths,
    private val env: EnvReader,
    private val log: LogSink,
    private val seams: McpHarnessSyncSeams,
) {
    /** The servers every harness is given, for [home]: what the person imported into Splice, `~/.claude.json`'s and
     *  registered services. */
    public fun inputs(home: Path): List<McpServerInput> =
        McpGlobalRead(home, log, McpServiceRegistry(home, env, paths), McpUserRegistry(paths)).inputs()

    public fun endpointPrefix(): String {
        val hubPort = McpHubPort(env).resolve()
        return if (seams.frontLive.live(paths.stateDir, hubPort)) {
            "http://127.0.0.1:$hubPort/mcp/"
        } else {
            controlPrefix()
        }
    }

    /** The daemon's own MCP address on its control port, where it answers the servers it holds itself (its mcp
     *  modes), as a launch is given them: the hub's front serves only the servers it starts. */
    public fun controlPrefix(): String {
        val state = TopologyStatePaths(env)
        val port = seams.controlPortOverride ?: state.controlPort(state.onDisk(), paths)
        return "http://127.0.0.1:$port/mcp/"
    }

    /** Always-on budgeted compact projection prefix served by the daemon for tool-budget-constrained harnesses. */
    public fun compactEndpoint(): splice.core.mcp.McpEndpoint =
        splice.core.mcp.McpEndpoint("${controlPrefix()}compact/", seams.bearerOverride ?: defaultBearer())

    public fun planner(endpointPrefix: String): McpSharing {
        val daemon = readDaemonConfig()
        val enabled = daemon?.mcpHosting ?: true
        val exclude = daemon?.mcpHostingExclude?.toSet().orEmpty()
        val share = McpShareChoice { daemon?.mcpShare ?: true }
        val bearer = seams.bearerOverride ?: defaultBearer()
        return McpSharing(
            enabled = enabled,
            exclude = exclude,
            endpointPrefix = endpointPrefix,
            bearer = bearer,
            rootsBound = FileMcpRootsVerdicts(paths.stateDir.resolve("mcp-roots-bound"), log),
            shareByDefault = share,
            isDirectory = DirectoryProbe { Files.isDirectory(Path.of(it)) },
        )
    }

    private fun defaultBearer(): McpBearer {
        val mgmtKey = MgmtKey(paths)
        return McpAccessKey(
            stateDir = paths.stateDir,
            managementFile = paths.mgmtKeyFile,
            log = log,
            source = mgmtKey::get,
        )
    }

    /** Only a genuinely absent starter file can use defaults. A booted file disappearing or
     *  failing to parse must not change the user's hosting policy on the next sync. */
    private fun readDaemonConfig(): DaemonConfig? {
        val snapshot = seams.snapshot ?: TopologySnapshot(TopologyLoader.configPath(env))
        if (seams.snapshot == null && Files.notExists(snapshot.path, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            HeldBack(snapshot.read()).daemon()
        } catch (failure: IllegalArgumentException) {
            throw IOException("Invalid MCP sharing configuration in splice.toml", failure)
        }
    }
}
