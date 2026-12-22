// NEW: Dec 21, 2026 — every MCP server of the person's in one place. Splice could already take servers in from each app
// and connect each app to them, as separate steps the person had to know; this is the two together, which `splice setup`,
// the installer and `splice mcp move` offer as one. Servers are copied into Splice's registry. `~/.claude.json` is left
// as it is: Splice reads its servers from there, a folder's own included, and hands every session it starts the shared
// address in their place. An app's file is backed up before it is written (AgyMcpConfigWriter, NativeCodexMcp).
package splice.setup.mcp.sync

import splice.client.mcp.McpServiceRegistry
import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.mcp.harness.DiscoveredMcpServer
import splice.mcp.harness.McpGlobalRead
import splice.mcp.harness.McpHarnessDiscovery
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.McpSyncReport
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.nio.file.Path
import java.time.Instant

/** What a move does now: the [servers] an app has and Splice does not, and the apps to connect, of which [unconnected]
 *  are not yet. */
public data class McpMove(
    public val servers: List<DiscoveredMcpServer>,
    public val apps: Set<McpHarness>,
    public val unconnected: Set<McpHarness>,
    private val anyServer: Boolean,
) {
    /** Whether there is anything to move: a server to take in, or an app to connect to the ones Splice has. */
    public val needed: Boolean get() = servers.isNotEmpty() || (anyServer && unconnected.isNotEmpty())
}

public class McpMoveAll(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader,
    private val seams: McpHarnessSyncSeams = McpHarnessSyncSeams(),
) {
    private val registry = McpUserRegistry(paths)

    public fun plan(): McpMove {
        val discovery = McpHarnessDiscovery(home, env, seams.osName)
        val held = McpGlobalRead(home, LogSink {}, McpServiceRegistry(home, env, paths), registry).invoke().keys
        // the first app to name a server has it: Claude Code's own first, as every other import takes them
        val servers = discovery.discover().distinctBy { it.name }.filter { it.name !in held }.sortedBy { it.name }
        val apps = discovery.detectedHarnesses()
        // Claude Code needs no file written: its launches carry the servers
        val unconnected = apps - registry.read().harnesses - McpHarness.CLAUDE
        return McpMove(servers, apps, unconnected, anyServer = servers.isNotEmpty() || held.isNotEmpty())
    }

    /** [move] done: its servers in Splice, then every app connected. Throws IOException when the registry can't be
     *  written, and then no app was touched. */
    public suspend fun run(move: McpMove): McpSyncReport {
        val now = Instant.now().toString()
        if (move.servers.isNotEmpty()) registry.merge(move.servers.map { it.toRecord(now) })
        return McpHarnessSync(home, paths, env, LogSink {}, seams).sync(move.apps)
    }
}
