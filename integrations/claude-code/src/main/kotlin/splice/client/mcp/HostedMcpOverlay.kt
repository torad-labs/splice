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
import splice.core.mcp.McpServerInput
import splice.core.mcp.McpSharing
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.name

private const val WRAPPED_FILE_PREFIX = "wrapped-mcp-"
private const val WRAPPED_FILE_SUFFIX = ".json"

/** The `--mcp-config` file a wrapped launch hands Claude Code: each of the operator's user-scope servers splice hosts,
 *  as the HTTP entry a head's home carries ([McpSharing.plan]). An entry passed this way replaces the user-scope one
 *  of the same name (Claude Code 2.1.296, Oct 12: one ast-grep, "Dynamically configured", its stdio command
 *  never spawned), so plain claude connects to the one hosted copy instead of starting its own, and ~/.claude.json
 *  stays as written. The entries carry the MCP-scoped bearer, so they go in an owner-only file in [dir], never in
 *  argv, which any process on the machine can read. Each launch has a file of its own, since two launches of one head
 *  in two folders name different servers: it is named for the launch's pid, or for no one when the launch gave none,
 *  and a later launch removes it once that process is gone, or a day after it was written. */
public class HostedMcpOverlay(
    private val home: Path,
    private val sharing: McpSharing,
    private val dir: Path,
    private val log: LogSink,
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(homeDir = home)),
    private val services: McpServiceRegistry = McpServiceRegistry(home),
) {
    /** The `--mcp-config <file>` of the launch with pid [launch], or nothing when there is nothing to pass. */
    public fun args(headKey: String, launch: String? = null): List<String> = arguments(file(headKey, launch))

    public fun file(headKey: String, launch: String? = null): Path? = overlay(headKey, launch, services.inputs())

    /** An isolated head receives services, not the rest of the person's user-scope servers. */
    public fun managedArgs(headKey: String, launch: String? = null): List<String> =
        arguments(write(headKey, launch, services.inputs(), emptySet()))

    /** Use the folder's actual winners, never reinsert a disabled service or promote an override's provenance. */
    internal fun selectedArgs(launch: HubLaunchFor, plan: McpLaunchPlan, managed: Set<String>): List<String> {
        val selected = plan.servers.filter { it.name in managed }.map {
            McpServerInput(it.name, it.entry, it.provenance)
        }
        val head = launch.overlayHead
        val file = if (head == null) {
            write(launch.configDir.fileName.toString(), launch.launch, selected, emptySet())
        } else {
            overlay(head, launch.launch, selected, managed)
        }
        return arguments(file)
    }

    private fun arguments(file: Path?): List<String> = file?.let { listOf("--mcp-config", it.toString()) }.orEmpty()

    private fun overlay(
        headKey: String,
        launch: String?,
        selected: List<McpServerInput>,
        masked: Set<String> = emptySet(),
    ): Path? {
        val local = servers().orEmpty()
        val imported = registry.entries()
        val base = (imported + local - masked).map { (name, entry) -> McpServerInput(name, entry) }
        val combined = (base + selected).associateBy { it.name }
        val pass = (imported.keys - local.keys) + selected.map { it.name }
        return write(headKey, launch, combined.values.toList(), combined.keys - pass)
    }

    private fun write(
        headKey: String,
        launch: String?,
        inputs: List<McpServerInput>,
        hostedOnly: Set<String>,
    ): Path? {
        val plan = sharing.plan(inputs, headKey.ifBlank { null })
        val names = plan.hosted.keys + (plan.rewritten.keys - hostedOnly)
        if (names.isEmpty()) return null
        val body = buildJsonObject {
            putJsonObject(Keys.MCP_SERVERS) {
                names.forEach { name -> plan.rewritten[name]?.let { put(name, it) } }
            }
        }
        val owner = launch?.toLongOrNull() ?: UUID.randomUUID()
        val file = dir.resolve("$WRAPPED_FILE_PREFIX${headKey.ifBlank { "claude" }}.$owner$WRAPPED_FILE_SUFFIX")
        return try {
            sweep()
            SecureFile.writeAtomic0600(file, body.toString())
            file
        } catch (unwritable: IOException) {
            log("[mcp] plain claude runs its own servers: ${SafeFailureText.render(unwritable)}\n")
            null
        }
    }

    private fun sweep() {
        if (!Files.isDirectory(dir)) return
        Files.newDirectoryStream(dir, "$WRAPPED_FILE_PREFIX*$WRAPPED_FILE_SUFFIX").use { files ->
            files.filter(::left).forEach(Files::deleteIfExists)
        }
    }

    /** Whether the launch [file] was written for is over: its process is gone, or it named none and is a day old. */
    private fun left(file: Path): Boolean {
        val pid = file.name.removeSuffix(WRAPPED_FILE_SUFFIX).substringAfterLast('.').toLongOrNull()
        if (pid != null) return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
        return file.toFile().lastModified() < System.currentTimeMillis() - Duration.ofDays(1).toMillis()
    }

    /** The person's user-scope `mcpServers`, as Claude Code reads them from ~/.claude.json while
     *  CLAUDE_CONFIG_DIR is unset. */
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
