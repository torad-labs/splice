package splice.control.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "Mcp-Session-Id"
private const val HELD_SESSIONS = 256
private const val INVALID = -32602

/** `/mcp/compact/{name}` as a client reaches it, in front of an MCP server on a real socket. */
class McpCompactWireTest {
    @Test
    fun `a folded call reaches the server with everything but its wrapper`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream) {
                val session = open("one")
                val meta = """{"progressToken":"p-1","claudecode/toolUseId":"toolu_1"}"""
                val wrapped = """{"name":"call_tool","_meta":$meta,"arguments":{"tool":"op_3","arguments":{"q":1}}}"""

                assertEquals("7", rpc(ask("one", session, call(7, wrapped)))["id"].toString())

                val sent = upstream.seen("tools/call").single().message?.get("params")
                assertEquals(Json.parseToJsonElement("""{"name":"op_3","_meta":$meta,"arguments":{"q":1}}"""), sent)
            }
        }
    }

    @Test
    fun `a folded call whose arguments are no object is refused before the server`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream) {
                val wrapped = """{"name":"call_tool","arguments":{"tool":"op_3","arguments":[1]}}"""
                val error = rpc(ask("one", open("one"), call(7, wrapped)))["error"]?.jsonObject

                assertEquals(INVALID, JsonScalars.int(error, "code"))
                assertEquals(emptyList<WireAsked>(), upstream.seen("tools/call"))
            }
        }
    }

    @Test
    fun `a paged catalog is listed whole and every page can be called`() {
        val paged = McpWireUpstream { asked ->
            val cursor = JsonScalars.str(asked.message?.get("params")?.jsonObject, "cursor")
            val page = if (cursor == null) tools(0..4, next = "second") else tools(5..9)
            if (asked.method == "tools/list") result(asked, page) else upstreamOf(folded, asked)
        }
        paged.use { upstream ->
            compact(upstream) {
                val session = open("one")
                val listed = rpc(ask("one", session, MCP_HOST_LIST)).getValue("result").jsonObject

                val names = listed.getValue("tools").jsonArray.map { JsonScalars.str(it.jsonObject, "name") }
                assertEquals(listOf("call_tool", "describe_tool"), names)
                assertTrue("nextCursor" !in listed)
                for (tool in listOf("op_1", "op_8")) {
                    val answer = rpc(ask("one", session, call(7, folded(tool))))
                    assertEquals(tool, JsonScalars.str(answer["result"]?.jsonObject, "ran"))
                }
                assertEquals(listOf(listOf("up-1"), listOf("up-1")), upstream.seen("tools/list").map { it.sessions })
            }
        }
    }

    @Test
    fun `the answer is the one event that answers the request, on a stream the server keeps open`() {
        val events = "event: message\ndata: {\"id\":7,\"method\":\"ping\"}\n\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":99,\"result\":{\"ran\":\"other\"}}\r\n\r\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":7,\ndata: \"result\":{\"ran\":\"mine\"}}\n\n"
        val streaming = McpWireUpstream { asked ->
            if (asked.method == "tools/call") {
                WireAnswer(events, type = "text/event-stream", held = true)
            } else {
                upstreamOf(folded, asked)
            }
        }
        streaming.use { upstream ->
            compact(upstream) {
                val answer = rpc(ask("one", open("one"), call(7, """{"name":"op_1"}""")))

                assertEquals("mine", JsonScalars.str(answer["result"]?.jsonObject, "ran"), "$answer")
            }
        }
    }

    @Test
    fun `a request the server leaves unanswered fails under its own id`() {
        val unrelated = """{"jsonrpc":"2.0","id":99,"result":{"ran":"other"}}"""
        for (body in listOf("", unrelated, "data: $unrelated\n\n")) {
            val silent = McpWireUpstream { asked ->
                if (asked.method == "tools/call") WireAnswer(body) else upstreamOf(folded, asked)
            }
            silent.use { upstream ->
                compact(upstream) {
                    val reply = ask("one", open("one"), call(7, """{"name":"op_1"}"""))

                    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, reply.status.value, body)
                    val answer = rpc(reply)
                    assertEquals("7", answer["id"].toString())
                    assertTrue("error" in answer, "$answer")
                }
            }
        }
    }

    @Test
    fun `a refused handshake begins no session`() {
        val refusing = McpWireUpstream { asked ->
            val error = """{"jsonrpc":"2.0","id":${asked.id},"error":{"code":-32000,"message":"no seats"}}"""
            WireAnswer(error, HttpStatus.INTERNAL_SERVER_ERROR)
        }
        refusing.use { upstream ->
            compact(upstream) {
                val reply = ask("one", null, MCP_HOST_INIT)

                assertNull(reply.headers[SESSION])
                assertTrue("no seats" in reply.bodyAsText())
            }
        }
    }

    @Test
    fun `one server cannot take or end another server's session`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream) {
                val session = open("one")
                ask("two", session, call(7, """{"name":"op_1"}"""))
                http.delete("/mcp/compact/two") { header(SESSION, session) }
                ask("one", session, call(8, """{"name":"op_1"}"""))

                assertEquals(listOf(listOf("up-2"), listOf("up-1")), upstream.seen("tools/call").map { it.sessions })
                assertEquals(listOf(listOf("up-2")), upstream.asked.filter { it.verb == "DELETE" }.map { it.sessions })
            }
        }
    }

    @Test
    fun `a configured session header never travels beside the real one`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream, mapOf("mcp-session-id" to "configured")) {
                ask("one", open("one"), call(7, """{"name":"op_1"}"""))

                assertEquals(listOf("up-1"), upstream.seen("tools/call").single().sessions)
            }
        }
    }

    @Test
    fun `the session pushed out by one too many is the least used and is ended upstream`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream) {
                val first = open("one")
                repeat(HELD_SESSIONS - 1) { open("one") }
                ask("one", first, call(7, """{"name":"op_1"}"""))
                open("one")

                assertEquals(listOf(listOf("up-2")), upstream.asked.filter { it.verb == "DELETE" }.map { it.sessions })
            }
        }
    }

    @Test
    fun `a message whose method or id is of the wrong type is refused before the server`() {
        McpWireUpstream { upstreamOf(folded, it) }.use { upstream ->
            compact(upstream) {
                for (body in listOf(
                    """{"jsonrpc":"2.0","id":1,"method":false}""",
                    """{"jsonrpc":"2.0","id":{},"method":"tools/list"}""",
                    """{"jsonrpc":"2.0","id":true,"method":"tools/list"}""",
                )) {
                    assertEquals(HttpStatus.BAD_REQUEST, ask("one", null, body).status.value, body)
                }
                assertEquals(emptyList<WireAsked>(), upstream.asked.toList())
            }
        }
    }

    private val folded = tools(0..9)

    private fun tools(numbers: IntRange, next: String? = null): String {
        val names = numbers.joinToString(",") { """{"name":"op_$it","inputSchema":{"type":"object"}}""" }
        return """{"tools":[$names]${next?.let { ""","nextCursor":"$it"""" }.orEmpty()}}"""
    }

    private fun folded(tool: String) = """{"name":"call_tool","arguments":{"tool":"$tool"}}"""

    private fun call(id: Int, params: String) = """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":$params}"""

    private fun result(asked: WireAsked, result: String) =
        WireAnswer("""{"jsonrpc":"2.0","id":${asked.id},"result":$result}""")

    /** Lists [listing] and answers a call with the name of the tool it ran. */
    private fun upstreamOf(listing: String, asked: WireAsked): WireAnswer = when (asked.method) {
        "tools/list" -> result(asked, listing)
        "tools/call" -> {
            val tool = JsonScalars.str(asked.message?.get("params")?.jsonObject, "name")
            result(asked, """{"ran":"$tool"}""")
        }
        else -> result(asked, """{"protocolVersion":"2025-11-25","capabilities":{}}""")
    }

    private suspend fun rpc(reply: HttpResponse): JsonObject = Json.parseToJsonElement(reply.bodyAsText()).jsonObject

    /** The compact endpoint over servers `one` and `two`, both at [upstream]. */
    private fun compact(
        upstream: McpWireUpstream,
        headers: Map<String, String> = emptyMap(),
        test: suspend CompactClient.() -> Unit,
    ) = testApplication {
        val entries = buildJsonObject {
            for (name in listOf("one", "two")) {
                putJsonObject(name) {
                    put("type", "http")
                    put("url", upstream.url)
                    putJsonObject("headers") { headers.forEach { (key, value) -> put(key, value) } }
                }
            }
        }
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", { "k" }, DirectoryProbe { false })
        val host = McpHost(
            sharing,
            { entries },
            McpHostConfig(requestTimeout = { 10.seconds }),
            log = LogSink {},
        )
        val routes = McpRoutes(host)
        application {
            routing {
                post("/mcp/compact/{name}") { routes.compactPost(call) }
                delete("/mcp/compact/{name}") { routes.compactDelete(call) }
            }
        }
        CompactClient(client).test()
    }

    private class CompactClient(val http: HttpClient) {
        suspend fun ask(server: String, session: String?, body: String): HttpResponse =
            http.post("/mcp/compact/$server") {
                session?.let { header(SESSION, it) }
                setBody(body)
            }

        suspend fun open(server: String): String = checkNotNull(ask(server, null, MCP_HOST_INIT).headers[SESSION])
    }
}
