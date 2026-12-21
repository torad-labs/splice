package splice.app.mcp

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

internal class McpTransport {
    fun transportOf(entry: JsonObject): String =
        JsonScalars.str(entry, "type") ?: if (JsonScalars.str(entry, "url") != null) "http" else "stdio"
}
