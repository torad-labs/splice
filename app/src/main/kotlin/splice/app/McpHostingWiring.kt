// Compose the daemon settings and project readers for shared MCP hosting.
// V4-146 (2026-09-20): McpInventoryWiring at the bottom of this file is the production wiring for
// the five-kind census (splice.client.mcp's McpSources.kt / McpInventory) — real filesystem roots
// around the same McpGlobalRead and McpSharing that serve launches, so the census can never
// disagree with what the real pipeline did for the canonical home.
package splice.app

import splice.client.mcp.GlobalMcpServersReader
import splice.client.mcp.PluginInlineReader
import splice.client.mcp.PluginMcpJsonReader
import splice.client.mcp.ProjectMcpServersReader
import splice.client.mcp.RepoMcpJsonReader
import splice.control.mcp.GlobalMcpServers
import splice.core.mcp.McpGlobalPlan
import splice.core.mcp.McpInventory
import splice.core.mcp.McpShareChoice
import splice.core.mcp.McpSharing
import splice.core.mcp.McpSourceKind
import splice.core.topology.DaemonConfig
import splice.launch.LaunchSpec
import java.nio.file.Path

internal data class McpHostingSettings(
    val enabled: Boolean = true,
    val exclude: Set<String> = emptySet(),
    /** The sharing choice, `[daemon] mcp_share`, read live at every decision (MCP hub step 3). */
    val share: McpShareChoice = McpShareChoice { true },
) {
    /** The topology's own words: absent `mcp_hosting` means on; the exclude list is optional. */
    internal fun with(daemon: DaemonConfig): McpHostingSettings =
        copy(enabled = daemon.mcpHosting ?: true, exclude = daemon.mcpHostingExclude?.toSet() ?: emptySet())
}

/** V4-146: production wiring for the five-kind MCP census. Built around the SAME [home], [sharing]
 *  and [global] the caller already constructed for the real hosting pipeline — the census asks
 *  McpSharing for the canonical home's actual plan rather than re-deriving eligibility, so it can
 *  never disagree with what the pipeline did; the four other readers only WIDEN what else is
 *  visible around that one rewritten file (this file's header). [heads] are the topology's launch
 *  specs: a head whose policy shares mcps is a home the materializer writes, so the servers in it are
 *  this daemon's copies and take the canonical plan's answer (v0.4.0 mcp review). */
internal class McpInventoryWiring(
    home: Path,
    sharing: McpSharing,
    global: GlobalMcpServers,
    heads: Collection<LaunchSpec>,
) {
    val inventory: McpInventory = McpInventory(
        readers = mapOf(
            McpSourceKind.GLOBAL to GlobalMcpServersReader(home),
            McpSourceKind.PROJECT to ProjectMcpServersReader(home),
            McpSourceKind.REPO to RepoMcpJsonReader(home),
            McpSourceKind.PLUGIN_MCP_JSON to PluginMcpJsonReader(home),
            McpSourceKind.PLUGIN_INLINE to PluginInlineReader(home),
        ),
        canonicalGlobalFile = home.resolve(".claude.json"),
        canonicalPlan = McpGlobalPlan { sharing.plan(global.inputs()) },
        materializedHomes = heads.filter { it.policy.sharesMcp() }.map { it.trees.own }.toSet(),
    )
}
