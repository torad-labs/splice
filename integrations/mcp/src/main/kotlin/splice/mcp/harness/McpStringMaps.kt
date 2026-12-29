package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Headers and environment variables as an MCP entry declares them. */
internal class McpStringMaps {
    /** [declared]'s scalar values in their order; a value that is null, an object or a list is left out. */
    fun read(declared: JsonObject?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        declared?.forEach { (name, value) -> JsonScalars.str(value)?.let { out[name] = it } }
        return out
    }
}
