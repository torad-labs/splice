package splice.control.mcp

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.control.mcp.compact.CompactHttpExchange
import splice.control.mcp.compact.CompactHttpReply
import splice.control.mcp.compact.McpCompactHost
import splice.control.mcp.inprocess.InProcessMcp
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.SESSION_HEADER
import splice.core.mcp.MCP_HEAD_HEADER
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfacePolicy
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus

private const val SERVER = "catalog"
private const val DISPATCH = "call_tool"
private const val DESCRIBE = "describe_tool"
private const val HIDDEN = "private_tool"
private const val ECHO = "echo"
private const val CHILD = "fake"
private const val REQUEST_ID = 27
private const val DENIED = -32003
private const val INVALID_PARAMS = -32602

class McpToolSurfaceTest : McpHostFixture() {
    private val evidence = Evidence()
    private val local = Catalog()

    private fun surface(pattern: String): McpEntryNames {
        val policy = ToolSurfacePolicy(listOf(pattern), disallowedCallMode = DisallowedToolCallMode.RETURN_TOOL_ERROR)
        return McpEntryNames(activeSurface = ActiveToolSurface(policy, pattern, evidence))
    }

    private fun request(name: String, target: String = ""): String =
        """{"jsonrpc":"2.0","id":$REQUEST_ID,"method":"tools/call",""" +
            """"params":{"name":"$name","arguments":{"tool":"$target","text":"ok"}}}"""

    private fun body(reply: McpReply): JsonObject {
        assertEquals(HttpStatus.OK, reply.status, reply.body)
        return json.parseToJsonElement(checkNotNull(reply.body)).jsonObject
    }

    private fun names(reply: McpReply): List<String?> =
        body(reply).getValue("result").jsonObject.getValue("tools").jsonArray.map {
            JsonScalars.str(it.jsonObject, "name")
        }

    private fun refused(reply: McpReply) {
        val rpc = body(reply)
        assertEquals(REQUEST_ID, JsonScalars.int(rpc, "id"))
        val error = rpc.getValue("error").jsonObject
        assertEquals(DENIED, JsonScalars.int(error, "code"))
        assertTrue("tool-surface policy" in JsonScalars.str(error, "message").orEmpty())
    }

    @Test
    fun `hosted lists are private views of a raw shared answer and the server route owns qualification`() =
        runBlocking {
            boot()
            val a = init()
            val b = init()
            val deny = surface("mcp__other__echo")
            val allow = surface("mcp__fake__echo")
            val empty = host.post(CHILD, a, MCP_HOST_LIST, entry = deny)
            assertTrue(names(empty).isEmpty())
            val listed = host.post(CHILD, b, MCP_HOST_LIST.replace("3", "9"), entry = allow)
            assertEquals(listOf(ECHO), names(listed))
            assertEquals(9, JsonScalars.int(body(listed), "id"))
            assertTrue("listing" in body(empty).getValue("result").jsonObject)
            assertEquals(listOf(ECHO), names(host.post(CHILD, a, MCP_HOST_LIST)))
            refused(host.post(CHILD, a, request(ECHO), entry = deny))
            refused(host.post(CHILD, a, request("mcp__other__echo"), entry = deny))
            val alias = init("alias")
            refused(host.post("alias", alias, request(ECHO), entry = allow))
            assertTrue(text(body(host.post(CHILD, b, request(ECHO), entry = allow))).endsWith("echo=ok"))
            assertEquals(List(3) { DisallowedToolCallMode.REFUSE }, evidence.modes)
        }

    private fun invalidParams(reply: McpReply) {
        val rpc = body(reply)
        assertEquals(REQUEST_ID, JsonScalars.int(rpc, "id"))
        assertEquals(INVALID_PARAMS, JsonScalars.int(rpc.getValue("error").jsonObject, "code"))
    }

    @Test
    fun `missing blank and malformed tool names are invalid params not denials`() = runBlocking {
        boot()
        val session = init()
        val policy = surface("*")
        for (value in listOf(null, """" """", "null", "false", "1", "{}", "[]")) {
            val direct = request(ECHO).replace(""""name":"echo",""", value?.let { """"name":$it,""" }.orEmpty())
            invalidParams(host.post(CHILD, session, direct, entry = policy))
            invalidParams(host.compact.post(CHILD, session, direct, entry = policy))
            for (wrapper in listOf(DISPATCH, DESCRIBE)) {
                val wrapped = request(wrapper).replace(""""tool":"",""", value?.let { """"tool":$it,""" }.orEmpty())
                invalidParams(host.compact.post(CHILD, session, wrapped, entry = policy))
            }
        }
        assertTrue(evidence.modes.isEmpty())
    }

    @Test
    fun `compact describe without a target keeps the catalog hint only without a policy`() = runBlocking {
        boot(inProcess = InProcessMcp { _, _, _ -> local })
        val missing = request(DESCRIBE).replace(""""tool":"",""", "")
        val hint = text(body(host.compact.post(SERVER, null, missing)))
        assertTrue(hint.startsWith("Unknown tool '' on $SERVER. Available tools: "), hint)
        assertTrue(HIDDEN in hint, hint)
        invalidParams(host.compact.post(SERVER, null, missing, entry = surface("*")))
        assertTrue(evidence.modes.isEmpty())
    }

    @Test
    fun `a compact client receives its session id only in the handshake`() = testApplication {
        boot()
        val routes = McpRoutes(host)
        application {
            routing { post("/compact/{name}") { routes.compactPost(call) } }
        }
        val path = "/compact/$CHILD"
        val header = "Mcp-Session-Id"
        val init = client.post(path) { setBody(MCP_HOST_INIT) }
        val session = checkNotNull(init.headers[header])
        val listing = client.post(path) {
            header(header, session)
            setBody(MCP_HOST_LIST)
        }
        assertEquals(null, listing.headers[header])
        assertTrue(ECHO in listing.bodyAsText())
    }

    @Test
    fun `in-process listings and calls use the launch headers and never the MCP transport id`() = testApplication {
        boot(inProcess = InProcessMcp { _, _, _ -> local })
        val lookup = McpPolicyLookup { session, owner, head ->
            val launched = owner == "owner" && head == "team"
            if (session == "bound" && launched) surface("mcp__catalog__op_1").activeSurface else null
        }
        val routes = McpRoutes(host, lookup)
        application {
            routing {
                post("/mcp/{name}") { routes.post(call) }
                post("/compact/{name}") { routes.compactPost(call) }
            }
        }
        val raw = client.post("/mcp/$SERVER") {
            header("Mcp-Session-Id", "bound")
            header(LAUNCH_OWNER_HEADER, "owner")
            header(MCP_HEAD_HEADER, "team")
            setBody(MCP_HOST_LIST)
        }
        assertTrue(HIDDEN in raw.bodyAsText())
        for ((path, headerName) in listOf("mcp" to SESSION_HEADER, "compact" to LocalLaunchHeaders.SPLICE_SESSION)) {
            val listed = client.post("/$path/$SERVER") {
                header(headerName, "bound")
                header(LAUNCH_OWNER_HEADER, "owner")
                header(MCP_HEAD_HEADER, "team")
                setBody(MCP_HOST_LIST)
            }.bodyAsText()
            assertTrue("op_1" in listed && HIDDEN !in listed, listed)
        }
        val policy = surface("mcp__catalog__op_1")
        refused(host.post(SERVER, null, request(HIDDEN), entry = policy))
        val allowed = host.post(SERVER, null, request("op_1"), entry = policy)
        assertEquals("op_1", text(body(allowed)))
    }

    @Test
    fun `compact descriptions calls and unknown-tool hints never reuse a less restricted projection`() =
        runBlocking {
            boot(inProcess = InProcessMcp { _, _, _ -> local })
            val compact = host.compact
            val policy = surface("mcp__catalog__op_*")
            val raw = compact.post(SERVER, null, MCP_HOST_LIST)
            assertTrue(HIDDEN in raw.body.orEmpty())
            val hint = compact.post(SERVER, null, request(DESCRIBE, "op_missing"), entry = policy)
            assertFalse(HIDDEN in text(body(hint)))
            val visible = compact.post(SERVER, null, MCP_HOST_LIST, entry = policy)
            assertEquals(listOf(DISPATCH, DESCRIBE), names(visible))
            assertFalse(HIDDEN in visible.body.orEmpty())
            val restricted = surface("mcp__catalog__private_tool")
            val smaller = compact.post(SERVER, null, MCP_HOST_LIST, entry = restricted)
            assertEquals(listOf(HIDDEN), names(smaller))
            refused(compact.post(SERVER, null, request(DESCRIBE, HIDDEN), entry = policy))
            refused(compact.post(SERVER, null, request(DISPATCH, HIDDEN), entry = policy))
            assertEquals(listOf(DisallowedToolCallMode.REFUSE), evidence.modes)
            val allowed = compact.post(SERVER, null, request(DISPATCH, "op_1"), entry = policy)
            assertEquals("op_1", text(body(allowed)))
            val desc = compact.post(SERVER, null, request(DESCRIBE, HIDDEN), entry = restricted)
            assertTrue(HIDDEN in text(body(desc)))
        }

    @Test
    fun `compact HTTP guards direct and wrapped calls and filters before folding`() = runBlocking {
        boot()
        val entries = json.parseToJsonElement("""{"catalog":{"type":"http","url":"https://example.invalid/"}}""")
        val exchange = CompactHttpExchange { _, _, _, body, _ ->
            val request = json.parseToJsonElement(checkNotNull(body)).jsonObject
            val result = when (JsonScalars.str(request, "method")) {
                "tools/list" -> buildJsonObject { put("tools", local.tools()) }
                "tools/call" -> buildJsonObject { put("ran", true) }
                else -> buildJsonObject {}
            }
            val reply = """{"jsonrpc":"2.0","id":${request["id"]},"result":$result}"""
            CompactHttpReply(HttpStatus.OK, "application/json", "upstream", reply)
        }
        val compact = McpCompactHost(host, GlobalMcpServers { entries.jsonObject }, LogSink {}, exchange)
        val id = compact.post(SERVER, null, MCP_HOST_INIT).sessionId
        val policy = surface("mcp__catalog__op_1")
        val list = compact.post(SERVER, id, MCP_HOST_LIST, entry = policy)
        assertEquals(listOf("op_1"), names(list))
        refused(compact.post(SERVER, id, request(HIDDEN), entry = policy))
        refused(compact.post(SERVER, id, request(DISPATCH, HIDDEN), entry = policy))
        refused(compact.post(SERVER, id, request(DESCRIBE, HIDDEN), entry = policy))
        val allowed = compact.post(SERVER, id, request(DISPATCH, "op_1"), entry = policy)
        assertTrue("ran" in body(allowed).getValue("result").jsonObject)
    }

    private class Evidence : ToolSurfaceEventSink {
        val modes = mutableListOf<DisallowedToolCallMode>()

        override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
            modes += mode
        }
    }

    private class Catalog : InProcessMcpServer {
        override fun tools(): JsonArray {
            val names = (1..8).map { "op_$it" } + HIDDEN
            return JsonArray(names.map { name -> buildJsonObject { put("name", name) } })
        }

        override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject =
            buildJsonObject {
                val result = buildJsonObject { put("text", tool) }
                put("content", JsonArray(listOf(result)))
            }

        override fun resources(): JsonArray = JsonArray(emptyList())
    }
}
