// Builds `--mcp-config` launch arguments and canonical stdio entry for `splice-peers`.
package splice.sessions.peerhost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.mcp.MCP_CONFIG_FLAG
import splice.core.mcp.PEER_MCP_SERVER
import splice.core.util.EnvReader
import splice.sessions.peercontrol.PEER_MCP_SESSION_ENDPOINT
import splice.storage.config.InstallPaths

/** Only an already registered exec launch can use the daemon directly. Other harnesses keep the parent-proving
 *  stdio command, including Desktop, whose actual Claude process may not be registered until its first call. */
public class PeerMcpLaunch(env: EnvReader) {
    public val command: String = InstallPaths(envReader = env).binDir.resolve("splice").toAbsolutePath().toString()
    public val args: List<String> = listOf("peer", "mcp")

    /** Claude Desktop's command line [argv] with the peer server after its words, before a `--`: the line may start with
     *  another wrapper in front of Claude Code, which hands Claude Code the words after its own. */
    public fun claudeArgs(argv: List<String>): List<String> {
        val split = argv.indexOf("--").takeIf { it >= 0 } ?: argv.size
        return argv.take(split) + listOf(MCP_CONFIG_FLAG, config().toString()) + argv.drop(split)
    }

    /** A splice launch's recipe [argv], Claude Code's binary first, with the peer server right after the binary as the
     *  one word `--mcp-config=<json>`, which takes no word after it as a value: every other word keeps the meaning it
     *  had, an option left without its value included. A relaunch knows the word as splice's (LaunchRecipeArgs). */
    public fun inFront(argv: List<String>, sessionPort: Int? = null): List<String> {
        val server = sessionPort?.let { port ->
            buildJsonObject {
                put("type", "http")
                put("url", "http://127.0.0.1:$port$PEER_MCP_SESSION_ENDPOINT")
            }
        } ?: entry()
        return argv.take(1) + "$MCP_CONFIG_FLAG=${config(server)}" + argv.drop(1)
    }

    /** Inline JSON payload for `--mcp-config=<json>` carrying only `splice-peers`. */
    public fun inlineConfig(): String = config().toString()

    private fun config(server: JsonObject = entry()): JsonObject =
        buildJsonObject { putJsonObject("mcpServers") { put(PEER_MCP_SERVER, server) } }

    public fun entry(): JsonObject = buildJsonObject {
        put("type", "stdio")
        put("command", command)
        put("args", JsonArray(args.map(::JsonPrimitive)))
    }
}
