// NEW: the harness (docs/specs/harness.md, decision 13). A worker that is a tool of an MCP server the hub runs: the
// server is the one the session would load in its folder, found by the name the declaration gives, and the tool is
// called with the declared fields as its arguments. A server with a command is started in the session's folder for the
// call and stopped when it ends; one at a URL (what the hub hosts for every session) is spoken to where it is.
package splice.harness.workers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.CapabilityWorker
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.harness.capabilities.WorkerMcpServers
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.nio.file.Path

/** What a call of a tool is sent: its [arguments], and the [meta] that rides beside them in the call's `_meta`. */
internal data class McpToolCall(val arguments: JsonObject, val meta: JsonObject)

/** One call of [tool] with [what], its progress to [progress], made over whichever wire the server's entry opens. */
private class McpCallOf(
    private val tool: String,
    private val what: McpToolCall,
    private val progress: WorkerProgress,
) {
    suspend fun over(wire: McpWire): WorkerEnd = McpConversation(wire).call(tool, what.arguments, what.meta, progress)
}

internal class McpWorker(
    private val servers: WorkerMcpServers,
    private val client: HttpClient,
    private val io: CoroutineDispatcher,
) {
    /** Calls the tool [worker] names on the server the session of [head] loads in [folder]. */
    suspend fun call(
        worker: CapabilityWorker.Mcp,
        head: String,
        folder: Path?,
        what: McpToolCall,
        progress: WorkerProgress,
    ): WorkerEnd {
        if (folder == null) return WorkerEnd.Failed("its session's folder could not be found")
        val entry = servers.servers(head, folder)[worker.server]
            ?: return WorkerEnd.Failed("the MCP hub has no server ${worker.server} for its session's folder")
        return try {
            conversed(entry, folder, McpCallOf(worker.tool, what, progress))
        } catch (failed: McpWireFailure) {
            // SAFE-RENDER-EXEMPT[2026-12-29]: an McpWireFailure holds splice's own words, never a key.
            WorkerEnd.Failed(failed.message.orEmpty())
        } catch (failure: IOException) {
            HandledFailures.record("mcp_worker.start", failure)
            WorkerEnd.Failed("it could not be started")
        }
    }

    /** [call] over a wire to the server [entry] declares, started in [folder] when it is a command, and closed once
     *  the call ends however it ends. Each wire is opened and closed in one expression, so its close is in sight. */
    private suspend fun conversed(entry: JsonObject, folder: Path, call: McpCallOf): WorkerEnd {
        if (JsonWire.string(entry).contains(VARIABLE)) {
            throw McpWireFailure("its entry names an environment variable, which splice does not fill in")
        }
        val type = JsonScalars.str(entry, "type")
        val command = JsonScalars.str(entry, "command")
        val url = JsonScalars.str(entry, "url")
        return when {
            command != null && speaks(type, "stdio") ->
                McpStdioWire(listOf(command) + strings(entry["args"]), pairs(entry["env"]), folder, io)
                    .use { call.over(it) }
            url != null && speaks(type, "http") ->
                McpHttpWire(client, uri(url), pairs(entry["headers"])).use { call.over(it) }
            else -> throw McpWireFailure("its entry is not one splice can speak to")
        }
    }

    /** Whether an entry of [type] is spoken to over [wire]: one that names no type is, by what else it names. */
    private fun speaks(type: String?, wire: String): Boolean = type == null || type == wire

    private fun uri(url: String): URI {
        val uri = try {
            URI(url)
        } catch (failure: URISyntaxException) {
            throw McpWireFailure("its url is not a URL", failure)
        }
        if (uri.scheme?.lowercase() !in HTTP_SCHEMES || uri.host == null) {
            throw McpWireFailure("its url is not an http or https address")
        }
        return uri
    }

    private fun strings(element: JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun pairs(element: JsonElement?): Map<String, String> = (element as? JsonObject).orEmpty()
        .mapNotNull { (name, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content } }
        .toMap()
}

private val HTTP_SCHEMES = setOf("http", "https")

/** why: Claude Code fills `${NAME}` in a server's entry from its own environment, which splice does not read. */
private const val VARIABLE = "\${"
