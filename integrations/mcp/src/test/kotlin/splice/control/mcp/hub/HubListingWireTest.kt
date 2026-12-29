package splice.control.mcp.hub

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpHandshakeBudget
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpServerInput
import splice.core.mcp.McpSharing
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val OLD = "old-server"

private const val LISTING = """{"server":"shared","initialize":{"serverInfo":{"name":"old","version":"1"}},""" +
    """"tools":{"tools":[{"name":"old_tool","inputSchema":{"type":"object"}}]}}"""

/** The front posts a server's tool list by name only, so the daemon binds it to the server that answered. */
class HubListingWireTest {
    @TempDir
    lateinit var state: Path

    private var command = OLD

    @Test
    fun `a list the old server answered after its entry changed is not kept as the new server's`() = testApplication {
        val hub = McpHubRoutes(hub())
        routing {
            post("/resolve") { hub.resolve(call) }
            post("/listing") { hub.listing(call) }
        }
        routed(checkNotNull(JsonScalars.str(resolved(client), HubFields.SOCKET)))

        command = "new-server"
        listed(client)
        assertNull(JsonScalars.str(resolved(client), "listing"))

        command = OLD
        listed(client)
        assertNotNull(JsonScalars.str(resolved(client), "listing"))
    }

    /** The front's saved state while its one route runs on the holder at [socket]. */
    private fun routed(socket: String) {
        val dir = Files.createDirectories(state.resolve(HubStorage.DIRECTORY))
        val route = """{"server":"shared","launch":"","socket":"$socket","generation":"g-1","shared":true}"""
        Files.writeString(dir.resolve(HubStorage.FRONT_STATE), """{"routes":{"shared":$route},"sessions":{}}""")
    }

    private suspend fun listed(client: HttpClient) {
        assertEquals(HubResponses.NO_CONTENT, client.post("/listing") { setBody(LISTING) }.status.value)
    }

    private suspend fun resolved(client: HttpClient): JsonObject =
        checkNotNull(JsonRpcCodec().parse(client.post("/resolve") { setBody("""{"server":"shared"}""") }.bodyAsText()))

    private fun hub(): McpHub = McpHub(
        McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", { "fixture" }, DirectoryProbe { false }),
        McpLaunchServers { _, _ -> listOf(McpServerInput("shared", buildJsonObject { put("command", command) })) },
        McpLaunchPlaces { null },
        McpHubPaths(state, state.resolve("unused-holder"), state),
        McpHandshakeBudget { 1.seconds },
        Dispatchers.Unconfined,
        LogSink {},
    )
}
