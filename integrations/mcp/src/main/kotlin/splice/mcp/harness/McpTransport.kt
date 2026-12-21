package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

public class McpTransport {
    public fun transportOf(entry: JsonObject): String =
        JsonScalars.str(entry, "type") ?: if (JsonScalars.str(entry, "url") != null) "http" else "stdio"
}
