// NEW: desktop-3p-parity (Nov 23, 2026). The MCP servers Splice gives Claude Desktop's gateway profile
// (`claude_desktop_config.json`): the person's own (what they imported into Splice, `~/.claude.json`'s and registered
// services) and the mcp modes the daemon answers itself (`DesktopOwnMcp`), each through `desktop-mcp`
// (`splice mcp stdio <name>`) by name alone, with no address, header or key written.
//
// Dec 26, 2026: the person's own are back. They were left out from Nov 29 because Claude Code, Codex and agy have them
// from elsewhere, but Desktop's chats and projects read this file alone and had none. A name in both places is one
// server to Claude Code, which keeps one of a name; a Gemini session leaves it to agy (seatd's translator does, and
// AgyMcpCoordinator), and a Gemini chat to Desktop (AgyChatFolder). `[desktop] mcp_exclude` in splice.toml keeps a
// server out of Desktop.
package splice.desktop.setup

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.McpServiceRegistry
import splice.core.config.Knob
import splice.core.config.UserHome
import splice.core.mcp.McpServerInput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.mcp.harness.McpGlobalRead
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** What Desktop should have: the servers it reaches through the bridge, by name ([bridged]), through the bridge
 *  [program] in splice's state folder (none when nothing is bridged and splice laid no bridge entries to take out),
 *  which asks the daemon on [port]; and the servers splice.toml keeps out of it ([excluded]). */
public data class DesktopMcpWanted(
    public val bridged: List<String> = emptyList(),
    public val program: DesktopPrograms? = null,
    public val port: Int = Knob.CONTROL_PORT.count().toInt(),
    public val excluded: Set<String> = emptySet(),
)

/** Where [DesktopProfileSync] learns which MCP servers Desktop should have. */
public fun interface DesktopMcpSource {
    public fun wanted(): DesktopMcpWanted
}

/** The person's own servers, then the mcp modes the daemon answers itself ([own], or the daemon's recorded list when
 *  omitted), less those splice.toml keeps out of Desktop, for the home and state folder [env] names unless given them,
 *  read afresh at each [wanted]. A server of the person's by a mode's name keeps that name, in Desktop or not. */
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
        val services = McpServiceRegistry(home, env, paths)
        val inputs = McpGlobalRead(home, LogSink {}, services, McpUserRegistry(paths)).inputs()
        val theirs = inputs.map { it.name }.toSet()
        val modes = (own ?: DesktopOwnMcp(paths.stateDir)).names().filter { it !in theirs }
        val excluded = DesktopLaunchToml(env).mcpExclude().toSet()
        val bridged = (inputs.filter(::bridgeable).map { it.name } + modes).filter { it !in excluded }
        val port = state.controlPort(state.onDisk(), paths)
        return DesktopMcpWanted(bridged, DesktopPrograms(paths.stateDir), port, excluded)
    }

    /** Whether the bridge can carry [server]: every kind but a WebSocket one, which it does not speak. */
    private fun bridgeable(server: McpServerInput): Boolean =
        JsonScalars.str(server.entry as? JsonObject, "type") != "ws"
}

/** An MCP server entry's keys, in Claude Code's config and Desktop's alike. */
internal const val MCP_COMMAND: String = "command"
internal const val MCP_ARGS: String = "args"
