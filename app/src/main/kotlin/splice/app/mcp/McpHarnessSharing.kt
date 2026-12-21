// Resolves the live Splice MCP endpoint prefix, MCP-scoped access bearer, and [McpSharing] planner
// (honoring `[daemon] mcp_hosting`, `mcp_hosting_exclude`, and `mcp_share`) for harness sync.
package splice.app.mcp

import splice.app.cli.AdminSupport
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
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.mcp.harness.McpGlobalRead
import splice.mcp.harness.McpHarnessSyncSeams
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.mcp.FileMcpRootsVerdicts
import splice.storage.mcp.McpUserRegistry
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Builds [McpSharing] and endpoint prefixes for [McpHarnessSync]. */
internal class McpHarnessSharing(
    private val paths: StatePaths,
    private val env: EnvReader,
    private val log: LogSink,
    private val seams: McpHarnessSyncSeams,
) {
    /** The servers every harness is given, for [home]: what the person imported into Splice, `~/.claude.json`'s and
     *  registered services. */
    fun inputs(home: Path): List<McpServerInput> =
        McpGlobalRead(home, log, McpServiceRegistry(home, env, paths), McpUserRegistry(paths)).inputs()

    fun endpointPrefix(): String {
        val hubPort = McpHubPort(env).resolve()
        return if (seams.frontLive.live(paths.stateDir, hubPort)) {
            "http://127.0.0.1:$hubPort/mcp/"
        } else {
            controlPrefix()
        }
    }

    /** The daemon's own MCP address on its control port, where it answers the servers it holds itself (its mcp
     *  modes), as a launch is given them: the hub's front serves only the servers it starts. */
    fun controlPrefix(): String = "http://127.0.0.1:${seams.controlPortOverride ?: AdminSupport.controlPort(env)}/mcp/"

    /** Always-on budgeted compact projection prefix served by the daemon for tool-budget-constrained harnesses. */
    fun compactEndpoint(): splice.core.mcp.McpEndpoint =
        splice.core.mcp.McpEndpoint("${controlPrefix()}compact/", seams.bearerOverride ?: defaultBearer())

    fun planner(endpointPrefix: String): McpSharing {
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

    private fun readDaemonConfig(): DaemonConfig? = try {
        val snapshot = seams.snapshot ?: TopologySnapshot(TopologyLoader.configPath(env))
        if (Files.isRegularFile(snapshot.path)) snapshot.read().daemon else null
    } catch (failure: IOException) {
        HandledFailures.record("mcp_harness_sharing.read_topology", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("mcp_harness_sharing.parse_topology", failure)
        null
    }
}
