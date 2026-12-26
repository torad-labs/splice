// The MCP servers agy starts itself in every session, from the `mcp_config.json` it keeps for the person (where
// `splice mcp sync` lists Splice's too).
package splice.provider.antigravity

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.parse.lenientJson
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import java.nio.file.Files
import java.nio.file.Path

/** agy's folder in the person's home, the one that holds its configuration there, and its MCP servers' file. */
internal const val GEMINI_FOLDER: String = ".gemini"
internal const val AGY_CONFIG_FOLDER: String = "config"
internal const val AGY_MCP_FILE: String = "mcp_config.json"

internal class AgyOwnServers(env: EnvReader) {
    private val file: Path =
        UserHome.dir(env).resolve(GEMINI_FOLDER).resolve(AGY_CONFIG_FOLDER).resolve(AGY_MCP_FILE)

    /** Their names, less those turned off there. */
    fun names(): Set<String> {
        if (!Files.isRegularFile(file)) return emptySet()
        val servers = JsonScalars.objectOrNull(lenientJson, Files.readString(file))?.get("mcpServers") as? JsonObject
        return servers.orEmpty().filterValues { (it as? JsonObject)?.get("disabled") != JsonPrimitive(true) }.keys
    }
}
