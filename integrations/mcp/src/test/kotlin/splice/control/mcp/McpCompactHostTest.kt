package splice.control.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.control.mcp.compact.CompactHttpExchange
import splice.control.mcp.compact.CompactHttpReply
import splice.control.mcp.compact.McpCompactHost
import splice.control.mcp.compact.McpCompactProjector
import splice.control.mcp.inprocess.InProcessMcp
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus

class McpCompactHostTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `projector keeps small servers direct with trimmed descriptions and folds large servers`() {
        val projector = McpCompactProjector()
        val smallTools = buildJsonArray {
            add(toolSpec("find_code", "x".repeat(500)))
            add(toolSpec("dump_tree", "Short description"))
        }
        val small = projector.project("ast-grep", smallTools)
        assertFalse(small.folded)
        assertEquals(2, small.tools.size)
        val trimmedDesc = JsonScalars.str(small.tools[0].jsonObject, "description").orEmpty()
        assertTrue(trimmedDesc.length <= 320 && trimmedDesc.endsWith("…"))

        val largeTools = buildJsonArray {
            repeat(40) { i -> add(toolSpec("catalog_tool_$i", "Detailed description for tool $i")) }
        }
        val large = projector.project("catalog", largeTools)
        assertTrue(large.folded)
        assertEquals(2, large.tools.size)
        assertEquals(
            listOf("call_tool", "describe_tool"),
            large.tools.map { JsonScalars.str(it.jsonObject, "name") },
        )
        assertEquals(40, large.catalog.size)
    }

    @Test
    fun `compact host folds large in-process server, describes schemas, and dispatches call_tool`() = runBlocking {
        val called = mutableListOf<Pair<String, JsonObject>>()
        val largeServer = object : InProcessMcpServer {
            override fun tools(): JsonArray = buildJsonArray {
                repeat(25) { i -> add(toolSpec("op_$i", "Operation $i")) }
            }

            override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject {
                called += tool to arguments
                return buildJsonObject {
                    put("isError", false)
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", "ran:$tool:${JsonScalars.str(arguments, "q")}")
                                },
                            )
                        },
                    )
                }
            }

            override fun resources(): JsonArray = JsonArray(emptyList())
        }
        val host = makeHost(JsonObject(emptyMap())) { name, _, _ -> largeServer.takeIf { name == "big" } }
        val init = host.compact.post("big", null, MCP_HOST_INIT)
        assertEquals(HttpStatus.OK, init.status)
        val sid = checkNotNull(init.sessionId)

        val listReply = host.compact.post("big", sid, MCP_HOST_LIST)
        val listedTools = json.parseToJsonElement(listReply.body.orEmpty())
            .jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
        assertEquals(listOf("call_tool", "describe_tool"), listedTools.map { JsonScalars.str(it.jsonObject, "name") })

        val descReq = """{"jsonrpc":"2.0","id":4,"method":"tools/call",""" +
            """"params":{"name":"describe_tool","arguments":{"tool":"op_7"}}}"""
        val descBody = host.compact.post("big", sid, descReq).body.orEmpty()
        assertTrue("Operation 7" in descBody, descBody)

        val callReq = """{"jsonrpc":"2.0","id":5,"method":"tools/call",""" +
            """"params":{"name":"call_tool","arguments":{"tool":"op_7","arguments":{"q":"hi"}}}}"""
        val callBody = host.compact.post("big", sid, callReq).body.orEmpty()
        assertTrue("ran:op_7:hi" in callBody, callBody)
        assertEquals("op_7", called.single().first)
    }

    @Test
    fun `compact host proxies configured HTTP servers over JSON and SSE and blocks recursive splice URLs`() =
        runBlocking {
            val seenCalls = mutableListOf<String>()
            val globalEntries = buildJsonObject {
                putJsonObject("catalog") {
                    put("type", "http")
                    put("url", "http://127.0.0.1:7740/mcp")
                    putJsonObject("headers") { put("X-Custom", "yes") }
                }
                putJsonObject("loop") {
                    put("type", "http")
                    put("url", "http://127.0.0.1:3096/mcp/compact/loop")
                }
            }
            val compact = McpCompactHost(
                makeHost(globalEntries),
                GlobalMcpServers { globalEntries },
                LogSink {},
                fakeUpstreamTransport(seenCalls),
            )
            val init = compact.post("catalog", null, MCP_HOST_INIT)
            assertEquals(HttpStatus.OK, init.status)
            val sid = checkNotNull(init.sessionId)

            val listed = compact.post("catalog", sid, MCP_HOST_LIST)
            val listedTools = json.parseToJsonElement(listed.body.orEmpty())
                .jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
            val toolNames = listedTools.map { JsonScalars.str(it.jsonObject, "name") }
            assertEquals(listOf("call_tool", "describe_tool"), toolNames)

            val callReq = """{"jsonrpc":"2.0","id":9,"method":"tools/call",""" +
                """"params":{"name":"call_tool","arguments":{"tool":"screen_3","arguments":{}}}}"""
            val callBody = compact.post("catalog", sid, callReq).body.orEmpty()
            assertTrue("upstream:screen_3" in callBody, callBody)
            assertEquals(
                listOf("initialize sid=null", "tools/list sid=up-sess-1", "tools/call sid=up-sess-1"),
                seenCalls,
            )
            assertEquals(HttpStatus.NOT_FOUND, compact.post("loop", null, MCP_HOST_INIT).status)
        }

    private fun fakeUpstreamTransport(seenCalls: MutableList<String>): CompactHttpExchange =
        CompactHttpExchange { _, _, headers, body, _ ->
            val parsed = body?.let { json.parseToJsonElement(it).jsonObject }
            val method = JsonScalars.str(parsed, "method")
            seenCalls += "$method sid=${headers["Mcp-Session-Id"]}"
            when (method) {
                "initialize" -> CompactHttpReply(
                    HttpStatus.OK,
                    "application/json",
                    "up-sess-1",
                    """{"jsonrpc":"2.0","id":${parsed?.get("id")},"result":{"protocolVersion":"2025-11-25",""" +
                        """"capabilities":{"tools":{}},"serverInfo":{"name":"catalog","version":"1"}}}""",
                )
                "tools/list" -> {
                    val toolsJson = buildJsonArray {
                        repeat(20) { i -> add(toolSpec("screen_$i", "Catalog screen action $i")) }
                    }
                    val payload = """{"jsonrpc":"2.0","id":${parsed?.get("id")},"result":{"tools":$toolsJson}}"""
                    CompactHttpReply(
                        HttpStatus.OK,
                        "text/event-stream",
                        "up-sess-1",
                        "event: message\ndata: $payload\n\n",
                    )
                }
                "tools/call" -> {
                    val toolName = JsonScalars.str(parsed?.get("params")?.jsonObject, "name")
                    val payload = """{"jsonrpc":"2.0","id":${parsed?.get("id")},"result":{"isError":false,""" +
                        """"content":[{"type":"text","text":"upstream:$toolName"}]}}"""
                    CompactHttpReply(HttpStatus.OK, "application/json", "up-sess-1", payload)
                }
                else -> CompactHttpReply(HttpStatus.ACCEPTED, null, "up-sess-1", "")
            }
        }

    private fun makeHost(entries: JsonObject, inProcess: InProcessMcp? = null): McpHost {
        val sharing = McpSharing(
            enabled = true,
            exclude = emptySet(),
            endpointPrefix = "http://127.0.0.1:3096/mcp/",
            bearer = { "k-test" },
            isDirectory = DirectoryProbe { false },
        )
        return McpHost(sharing, GlobalMcpServers { entries }, log = LogSink {}, inProcess = inProcess)
    }

    private fun toolSpec(name: String, description: String): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("q") { put("type", "string") }
            }
        }
    }
}
