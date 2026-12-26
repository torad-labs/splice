// NEW: desktop-3p-parity (Nov 23, 2026). What Splice writes into Claude Desktop's gateway profile
// (`claude_desktop_config.json`): only Desktop-only MCP modes that the daemon answers itself (`DesktopOwnMcp`),
// bridged through `desktop-mcp` (`splice mcp stdio <name>`) by name alone, with no address, header or key written.
// Splice's general MCP servers (imported, `~/.claude.json`, registered services) translate to Claude Code (via the
// launch overlay), Codex, and agy (`~/.gemini/config/mcp_config.json`), keeping `claude_desktop_config.json` for
// Claude Desktop connectors and Desktop-only modes without dual-registering general servers across harnesses.
// A server of the person's by a mode's name still keeps the name (`theirs`), and returning `DesktopPrograms` lets
// `DesktopMcpEntries` prune any legacy Splice-laid `desktop-mcp` entries while leaving user connectors untouched.
package splice.desktop.setup

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.McpServiceRegistry
import splice.core.config.Knob
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.mcp.harness.McpGlobalRead
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** What Desktop should have: any [stdio] servers it starts itself, each as Desktop's `mcpServers` spells one, and the
 *  servers it reaches through the bridge, by name ([bridged]), through the bridge [program] in splice's state folder
 *  (none when nothing is bridged and splice laid no bridge entries to take out), which asks the daemon on [port]. */
public data class DesktopMcpWanted(
    public val stdio: JsonObject = JsonObject(emptyMap()),
    public val bridged: List<String> = emptyList(),
    public val program: DesktopPrograms? = null,
    public val port: Int = Knob.CONTROL_PORT.count().toInt(),
)

/** Where [DesktopProfileSync] learns which MCP servers Desktop should have. */
public fun interface DesktopMcpSource {
    public fun wanted(): DesktopMcpWanted
}

/** Desktop-only MCP modes the daemon answers itself ([own], or the daemon's recorded list when omitted), for the home
 *  and state folder [env] names unless given them, read afresh at each [wanted]. General Splice MCP servers are not
 *  written into `claude_desktop_config.json` (they translate to Claude Code, Codex, and agy), while any server of the
 *  person's by a mode's name still keeps that name. */
public class SpliceDesktopMcp(
    private val env: EnvReader,
    private val homeAt: Path? = null,
    private val pathsAt: StatePaths? = null,
    private val own: DesktopOwnMcp? = null,
) : DesktopMcpSource {
    override fun wanted(): DesktopMcpWanted {
        val home = homeAt ?: UserHome.dir(env)
        val state = TopologyStatePaths(env, home)
        val paths = pathsAt ?: state.current()
        // Only the names of the person's own MCP servers matter here (never keys or planning): a mode never claims
        // a name the person already uses, and general Splice MCP servers stay out of `claude_desktop_config.json`.
        val services = McpServiceRegistry(home, env, paths)
        val globals = McpGlobalRead(home, LogSink {}, services, McpUserRegistry(paths))
        val theirs = globals.inputs().map { it.name }.toSet()
        val bridged = (own ?: DesktopOwnMcp(paths.stateDir)).names().filter { it !in theirs }
        val port = state.controlPort(state.onDisk(), paths)
        return DesktopMcpWanted(JsonObject(emptyMap()), bridged, DesktopPrograms(paths.stateDir), port)
    }
}

/** An MCP server entry's keys, in Claude Code's config and Desktop's alike. */
internal const val MCP_COMMAND: String = "command"
internal const val MCP_ARGS: String = "args"
