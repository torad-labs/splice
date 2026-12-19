// A service that serves its MCP tools itself registers one HTTP endpoint instead of a process to launch.
// What a session holds is the file its launch hands Claude Code (HostedMcpOverlay), so that file is read here.
package splice.client.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpSharing
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

// why: the entry `splice mcp install NAME --endpoint` registers for a service that answers on its own port
private const val ENDPOINT = """{"type":"http","url":"http://127.0.0.1:7740/mcp"}"""
private const val REGISTERED = """{"server":$ENDPOINT,"provenance":"registered_service"}"""

class ServiceEndpointLaunchTest {
    @TempDir
    lateinit var tmp: Path

    private val state: Path get() = tmp.resolve("state")
    private val home: Path get() = tmp.resolve("home")
    private val nothingSet = EnvReader { null }
    private val services by lazy { McpServiceRegistry(home, nothingSet, StatePaths(state, nothingSet, home)) }
    private val sharing by lazy {
        val key = McpAccessKey(stateDir = state) { "synthetic" }
        McpSharing(enabled = true, exclude = emptySet(), endpointPrefix = "http://127.0.0.1:3096/mcp/", bearer = key)
    }

    @Test
    fun `a service registered by its own endpoint reaches a wrapped launch as that entry, and splice hosts nothing`() {
        Files.createDirectories(services.file("catalog").parent)
        Files.writeString(services.file("catalog"), REGISTERED)

        val file = checkNotNull(
            HostedMcpOverlay(home, sharing, state, LogSink {}, services = services).file("claude-splice"),
        ) {
            "the launch was handed no --mcp-config file, so its session holds no service tool"
        }

        val servers = Json.parseToJsonElement(Files.readString(file)).jsonObject.getValue("mcpServers").jsonObject
        assertEquals(mapOf("catalog" to Json.parseToJsonElement(ENDPOINT)), servers.toMap())
        assertEquals(emptySet<String>(), sharing.plan(services.inputs()).hosted.keys, "the service serves it itself")
    }
}
