package splice.core.mcp

/** The MCP server a session reaches its peers through: `mcp__splice-peers__*` in Claude Code. */
public const val PEER_MCP_SERVER: String = "splice-peers"

/** Claude Code's flag that names an MCP config file: the one declaration, read back by a relaunch
 *  (LaunchRecipeArgs) to tell splice's own words from the person's. */
public const val MCP_CONFIG_FLAG: String = "--mcp-config"
