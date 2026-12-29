// The MCP servers agy starts itself in every session, from the `mcp_config.json` it keeps for the person (where
// `splice mcp sync` lists Splice's too).
package splice.provider.antigravity

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.parse.lenientJson
import splice.core.topology.profile.GEMINI_FOLDER
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The folder of `~/.gemini` that holds agy's configuration, and its MCP servers' file there. */
internal const val AGY_CONFIG_FOLDER: String = "config"
internal const val AGY_MCP_FILE: String = "mcp_config.json"

internal class AgyOwnServers(env: EnvReader, private val log: LogSink) {
    private val file: Path =
        UserHome.dir(env).resolve(GEMINI_FOLDER).resolve(AGY_CONFIG_FOLDER).resolve(AGY_MCP_FILE)

    /** Their names, less those turned off there; none, said to [log], when the file cannot be read. */
    fun names(): Set<String> {
        if (!Files.isRegularFile(file)) return emptySet()
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("antigravity.agy_own_servers.read_file", failure)
            log("[antigravity] could not read ${file.fileName}\n")
            return emptySet()
        }
        val servers = JsonScalars.objectOrNull(lenientJson, text)?.get("mcpServers") as? JsonObject
        return servers.orEmpty().filterValues { (it as? JsonObject)?.get("disabled") != JsonPrimitive(true) }.keys
    }
}
