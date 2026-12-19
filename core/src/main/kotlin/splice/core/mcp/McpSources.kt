package splice.core.mcp

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/** The five structurally different places an MCP server can be declared on this box. */
public enum class McpSourceKind {
    GLOBAL, PROJECT, REPO, PLUGIN_MCP_JSON, PLUGIN_INLINE,
}

/** One server NAME found in one FILE — the unit the census counts. [scope] is the project directory for PROJECT/REPO,
 *  the plugin's own directory for PLUGIN_*, null for GLOBAL. */
public data class McpRegistration(
    val kind: McpSourceKind,
    val name: String,
    val sourceFile: Path,
    val scope: Path?,
    val entry: JsonObject,
)

/** What one kind's reader looked at. */
public data class McpSourceScan(
    val kind: McpSourceKind,
    val rootsScanned: List<Path>,
    val filesScanned: List<Path>,
    val registrations: List<McpRegistration>,
)

/** Reads one kind, once, never cached. */
public fun interface McpSourceReader {
    public operator fun invoke(): McpSourceScan
}
