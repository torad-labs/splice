package splice.mcp.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.GlobalMcpServers
import splice.core.json.SpliceJson
import splice.core.mcp.McpServerInput
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import splice.storage.io.KeptReading
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** `mcpServers` from `<home>/.claude.json`; absent, unreadable or malformed reads as no servers,
 *  matching the materializer's tolerant global read — a bad operator file never fails a launch. */
public class McpGlobalRead(
    home: Path,
    private val log: LogSink = LogSink(DaemonLog::write),
    private val services: splice.client.mcp.McpServiceRegistry = splice.client.mcp.McpServiceRegistry(home),
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(homeDir = home)),
) : GlobalMcpServers {
    /** The servers a config declares; [reason] says why there are none when it cannot be used. */
    private data class Declared(val servers: JsonObject = JsonObject(emptyMap()), val reason: String? = null)

    private val json = SpliceJson.ignoreUnknown
    private val file = home.resolve(".claude.json")
    private val config = KeptReading(file) { declaredIn(Files.readString(it)) }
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
        val read = if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) read() else Declared()
        val reason = read.reason
        if (reason != null && reason != lastFailure) {
            log("[mcp-host] ${LogSafe.str(reason)}; server discovery unavailable (file content withheld)\n")
        }
        lastFailure = reason
        return read.servers
    }

    private fun read(): Declared = try {
        config.current()
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("mcp_global_read.read_missing", failure)
        val present = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
        Declared(reason = if (present) "global MCP configuration is unreadable" else null)
    } catch (failure: IOException) {
        HandledFailures.record("mcp_global_read.read_config", failure)
        Declared(reason = "global MCP configuration is unreadable")
    }

    private fun declaredIn(text: String): Declared {
        val parsed = parse(text) ?: return Declared(reason = "global MCP configuration is malformed")
        return when (val servers = parsed["mcpServers"]) {
            null -> Declared()
            is JsonObject -> Declared(servers)
            is JsonArray, is JsonPrimitive -> Declared(reason = "global MCP server map is malformed")
        }
    }

    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("mcp_global_read.parse_config", failure)
        null
    }
}
