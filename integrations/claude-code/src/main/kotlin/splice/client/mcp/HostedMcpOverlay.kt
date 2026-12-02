// NEW: Oct 12, 2026 (V4-445) — a plain `claude` reaches the servers splice hosts
// without a write to ~/.claude.json. Plain claude sessions each ran their own uvx ast-grep: 45 copies, 3.0 GiB.
package splice.client.mcp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.putJsonObject
import splice.client.Keys
import splice.core.config.StatePaths
import splice.core.mcp.McpUserRegistry
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** The `--mcp-config` file a wrapped launch hands Claude Code: each of the operator's user-scope servers splice hosts,
 *  as the HTTP entry a head's home carries ([McpSharing.plan]). An entry passed this way replaces the user-scope one
 *  of the same name (Claude Code 2.1.296, Oct 12: one ast-grep, "Dynamically configured", its stdio command
 *  never spawned), so plain claude connects to the one hosted copy instead of starting its own, and ~/.claude.json
 *  stays as written. The entries carry the MCP-scoped bearer, so they go in an owner-only file in [dir], never in
 *  argv, which any process on the machine can read. */
public class HostedMcpOverlay(
    private val home: Path,
    private val sharing: McpSharing,
    private val dir: Path,
    private val log: LogSink,
    private val temple: TempleMcpEntry = TempleMcpEntry(home),
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(homeDir = home)),
) {
    /** The launch's `--mcp-config <file>`, or nothing when [file] is null. */
    public fun args(headKey: String, templeEntry: McpServerInput? = selectedTemple()): List<String> =
        file(headKey, templeEntry)?.let { listOf("--mcp-config", it.toString()) }.orEmpty()

    /** The file for a launch of [headKey], or null when nothing is hosted or that file cannot be read: the launch then
     *  runs over the existing servers as before. Rewritten per launch, so it follows the file and the bearer. */
    public fun file(headKey: String, templeEntry: McpServerInput? = selectedTemple()): Path? {
        val local = servers().orEmpty()
        val imported = registry.entries()
        val combined = JsonObject(imported + local - TEMPLE_MCP_NAME + templeEntries(templeEntry))
        val registryOnly = imported.keys - local.keys
        return write(combined, headKey, templeEntry, registryOnly)
    }

    /** A head that isolates the person's other MCP servers still receives the registered Temple service. */
    public fun managedArgs(headKey: String, templeEntry: McpServerInput? = selectedTemple()): List<String> =
        write(templeEntries(templeEntry), headKey, templeEntry, emptySet())
            ?.let { listOf("--mcp-config", it.toString()) }.orEmpty()

    private fun selectedTemple(): McpServerInput? = temple.server()?.let { server ->
        McpServerInput(server.name, server.entry, server.provenance)
    } ?: (servers()?.get(TEMPLE_MCP_NAME) as? JsonObject)?.let { McpServerInput(TEMPLE_MCP_NAME, it) }
        ?: (registry.entries()[TEMPLE_MCP_NAME] as? JsonObject)?.let { McpServerInput(TEMPLE_MCP_NAME, it) }

    private fun templeEntries(entry: McpServerInput?): JsonObject =
        JsonObject(entry?.let { mapOf(TEMPLE_MCP_NAME to it.entry) }.orEmpty())

    private fun write(
        servers: JsonObject,
        headKey: String,
        templeEntry: McpServerInput?,
        registryOnly: Set<String>,
    ): Path? {
        val inputs = servers.map { (name, entry) ->
            templeEntry?.takeIf { it.name == name } ?: McpServerInput(name, entry)
        }
        val plan = sharing.plan(inputs, headKey.ifBlank { null })
        val names = plan.hosted.keys + registryOnly.filter { it in servers } +
            listOf(TEMPLE_MCP_NAME).filter { it in servers }
        if (names.isEmpty()) return null
        val body = buildJsonObject {
            putJsonObject(Keys.MCP_SERVERS) {
                names.forEach { name -> plan.rewritten[name]?.let { put(name, it) } }
            }
        }
        val file = dir.resolve("wrapped-mcp-${headKey.ifBlank { "claude" }}.json")
        return try {
            SecureFile.writeAtomic0600(file, body.toString())
            file
        } catch (unwritable: IOException) {
            log("[mcp] plain claude runs its own servers: ${SafeFailureText.render(unwritable)}\n")
            null
        }
    }

    /** His user-scope `mcpServers`, as Claude Code reads them from ~/.claude.json while CLAUDE_CONFIG_DIR is unset. */
    private fun servers(): JsonObject? = try {
        Json.parseToJsonElement(Files.readString(home.resolve(Keys.CLAUDE_JSON))).jsonObject[Keys.MCP_SERVERS]
            as? JsonObject
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("hosted_mcp_overlay.claude_json_absent", failure)
        null
    } catch (unreadable: IOException) {
        log("[mcp] ~/.claude.json unreadable, plain claude runs its own: ${SafeFailureText.render(unreadable)}\n")
        null
    } catch (malformed: SerializationException) {
        log("[mcp] ~/.claude.json is not JSON, plain claude runs its own servers (${malformed::class.simpleName})\n")
        null
    } catch (malformed: IllegalArgumentException) {
        log("[mcp] ~/.claude.json is not an object, plain claude runs its own (${malformed::class.simpleName})\n")
        null
    }
}
