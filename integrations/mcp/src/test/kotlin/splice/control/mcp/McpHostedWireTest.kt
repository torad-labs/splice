package splice.control.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.storage.config.StatePaths
import splice.storage.mcp.McpToolResultStore
import java.nio.file.Path
import java.util.UUID

private const val SESSION = "Mcp-Session-Id"

/** `/mcp/{name}` as a client reaches it, in front of a hosted child process. */
class McpHostedWireTest {
    @Test
    fun `a captured result names the server its client called, whichever name started the process`(
        @TempDir dir: Path,
    ) {
        val store = McpToolResultStore(StatePaths(baseOverride = dir))
        hosted(McpHostConfig.Runtime(capture = McpHostConfig.Capture(store, Dispatchers.IO))) { client ->
            for (name in listOf("fake", "alias")) {
                val id = "toolu_splice_${UUID.randomUUID()}"
                call(client, name, """{"claudecode/toolUseId":"$id"}""", "application/json")

                val read = store.read(id, buildJsonObject { put("op", "progress") })
                val found = assertInstanceOf(McpToolResultStore.Read.Found::class.java, read, "$read")
                assertEquals(name, found.receipt.server)
            }
        }
    }

    @Test
    fun `an answer is streamed only to a client that takes an event stream`() {
        hosted(McpHostConfig.Runtime()) { client ->
            val expected = mapOf(
                "application/json, text/event-stream" to "text/event-stream",
                "application/json, text/event-stream;q=0" to "application/json",
                "application/json, text/event-stream-extra" to "application/json",
            )
            for ((accept, answered) in expected) {
                val reply = call(client, "fake", """{"progressToken":"p"}""", accept)
                assertEquals(answered, reply.headers[HttpHeaders.ContentType]?.substringBefore(';'), accept)
            }
        }
    }

    @Test
    fun `resuming a server that does not run says so`() {
        hosted(McpHostConfig.Runtime()) { client ->
            assertEquals(HttpStatus.NOT_FOUND, client.post("/resume/fake").status.value)
        }
    }

    /** One call that reports progress before it answers, in a session of its own. */
    private suspend fun call(client: HttpClient, name: String, meta: String, accept: String): HttpResponse {
        val session = checkNotNull(client.post("/mcp/$name") { setBody(MCP_HOST_INIT) }.headers[SESSION])
        return client.post("/mcp/$name") {
            header(SESSION, session)
            header(HttpHeaders.Accept, accept)
            setBody(
                """{"jsonrpc":"2.0","id":7,"method":"tools/call",""" +
                    """"params":{"name":"echo","_meta":$meta,"arguments":{"op":"progress"}}}""",
            )
        }
    }

    private fun hosted(runtime: McpHostConfig.Runtime, test: suspend (HttpClient) -> Unit) = testApplication {
        val entries = JsonObject(mapOf("fake" to FakeMcpServer.entry(), "alias" to FakeMcpServer.entry()))
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", { "k" }, DirectoryProbe { false })
        val host = McpHost(sharing, { entries }, McpHostConfig(runtime = runtime), log = LogSink {})
        val routes = McpRoutes(host)
        application {
            routing {
                post("/mcp/{name}") { routes.post(call) }
                post("/resume/{name}") {
                    val reply = host.replacements.resume(call.parameters["name"].orEmpty())
                    call.respondText(reply.body.orEmpty(), status = io.ktor.http.HttpStatusCode.fromValue(reply.status))
                }
            }
        }
        try {
            test(client)
        } finally {
            host.stop()
        }
    }
}
