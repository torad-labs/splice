package splice.mcp.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import splice.control.mcp.GlobalMcpServers
import splice.core.mcp.McpServerInput
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** `mcpServers` from `<home>/.claude.json`; absent, unreadable or malformed reads as no servers,
 *  matching the materializer's tolerant global read — a bad operator file never fails a launch. */
public class McpGlobalRead(
    private val home: Path,
    private val log: LogSink = LogSink(DaemonLog::write),
    private val services: splice.client.mcp.McpServiceRegistry = splice.client.mcp.McpServiceRegistry(home),
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(homeDir = home)),
) : GlobalMcpServers {
    private val json = Json { ignoreUnknownKeys = true }
    private var lastFailure: String? = null

    @Synchronized
    override fun invoke(): JsonObject = JsonObject(inputs().associate { it.name to it.entry })

    @Synchronized
    override fun inputs(): List<McpServerInput> {
        val imported = registry.entries().map { (name, entry) -> McpServerInput(name, entry) }
        val declared = declared().map { (name, entry) -> McpServerInput(name, entry) }
        return (imported + declared + services.inputs()).associateBy(McpServerInput::name).values.toList()
    }

    private fun declared(): JsonObject {
        val file = home.resolve(".claude.json")
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return empty(null)
        val text = readFileText(file) ?: return buildJsonObject {}
        val parsed = parse(text)
        val servers = parsed?.get("mcpServers") as? JsonObject
        return when {
            parsed == null -> empty("global MCP configuration is malformed")
            servers != null -> servers.also { lastFailure = null }
            parsed.containsKey("mcpServers") -> empty("global MCP server map is malformed")
            else -> empty(null)
        }
    }

    private fun readFileText(file: Path): String? = try {
        Files.readString(file)
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("mcp_global_read.read_missing", failure)
        val present = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
        empty(if (present) "global MCP configuration is unreadable" else null)
        null
    } catch (failure: IOException) {
        HandledFailures.record("mcp_global_read.read_config", failure)
        empty("global MCP configuration is unreadable")
        null
    }

    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("mcp_global_read.parse_config", failure)
        null
    }

    private fun empty(reason: String?): JsonObject {
        if (reason != null && reason != lastFailure) {
            log("[mcp-host] $reason; server discovery unavailable (file content withheld)\n")
        }
        lastFailure = reason
        return buildJsonObject {}
    }
}
