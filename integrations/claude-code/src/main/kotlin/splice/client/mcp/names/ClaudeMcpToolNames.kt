package splice.client.mcp.names

import splice.core.turn.McpQualifiedName

/** Policy matching and client declarations must use exactly the same qualified name. */
public object ClaudeMcpToolNames {
    public fun name(server: String, tool: String): String = McpQualifiedName.name(server, tool)
}
