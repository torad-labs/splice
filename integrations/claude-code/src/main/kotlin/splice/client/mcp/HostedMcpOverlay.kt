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
    temple: TempleMcpEntry? = null,
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(homeDir = home)),
    private val services: McpServiceRegistry = temple?.services ?: McpServiceRegistry(home),
) {
    /** The launch's `--mcp-config <file>`, or nothing when there is nothing to pass. */
    public fun args(headKey: String): List<String> = arguments(file(headKey))

    public fun file(headKey: String): Path? = overlay(headKey, services.inputs())

    /** An isolated head receives services, not the rest of the person's user-scope servers. */
    public fun managedArgs(headKey: String): List<String> {
        val inputs = services.inputs()
        val missing = McpServiceCompatibility.names - inputs.map { it.name }.toSet()
        val legacy = missing.mapNotNull { name ->
            val entry = servers()?.get(name) as? JsonObject ?: registry.entries()[name] as? JsonObject
            entry?.let { McpServerInput(name, it) }
        }
        return arguments(write(headKey, inputs + legacy, emptySet()))
    }

    /** Keep the original single-entry API at the boundary. An explicit null means the service was disabled. */
    public fun args(headKey: String, templeEntry: McpServerInput?): List<String> = arguments(file(headKey, templeEntry))

    public fun file(headKey: String, templeEntry: McpServerInput?): Path? =
        overlay(headKey, listOfNotNull(templeEntry), McpServiceCompatibility.names)

    public fun managedArgs(headKey: String, templeEntry: McpServerInput?): List<String> =
        arguments(write(headKey, listOfNotNull(templeEntry), emptySet()))

    /** Use the folder's actual winners, never reinsert a disabled service or promote an override's provenance. */
    internal fun selectedArgs(launch: HubLaunchFor, plan: McpLaunchPlan, managed: Set<String>): List<String> {
        val selected = plan.servers.filter { it.name in managed }.map {
            McpServerInput(it.name, it.entry, it.provenance)
        }
        val head = launch.overlayHead
        val file = if (head == null) {
            write(launch.configDir.fileName.toString(), selected, emptySet())
        } else {
            overlay(head, selected, managed)
        }
        return arguments(file)
    }

    private fun arguments(file: Path?): List<String> = file?.let { listOf("--mcp-config", it.toString()) }.orEmpty()

    private fun overlay(headKey: String, selected: List<McpServerInput>, masked: Set<String> = emptySet()): Path? {
        val local = servers().orEmpty()
        val imported = registry.entries()
        val base = (imported + local - masked).map { (name, entry) -> McpServerInput(name, entry) }
        val combined = (base + selected).associateBy { it.name }
        val pass = (imported.keys - local.keys) + McpServiceCompatibility.names + selected.map { it.name }
        return write(headKey, combined.values.toList(), combined.keys - pass)
    }

    private fun write(headKey: String, inputs: List<McpServerInput>, hostedOnly: Set<String>): Path? {
        val plan = sharing.plan(inputs, headKey.ifBlank { null })
        val names = plan.hosted.keys + (plan.rewritten.keys - hostedOnly)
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
