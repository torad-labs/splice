package splice.control.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.client.mcp.DirectoryProbe
import splice.client.mcp.McpSharing
import splice.control.mcp.compact.CompactHttpExchange
import splice.control.mcp.compact.CompactHttpReply
import splice.control.mcp.compact.McpCompactHost
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

private const val SERVER_NAME = "temple"
private const val TOOL = "screen_read"
private const val BEARER = "Bearer s3cret-token"
private const val LEAKY_BODY = "s3cret-upstream-body"

private val SESSION_LOST_ONCE: Map<String, (JsonElement?) -> CompactHttpReply> = mapOf(
    "http 404" to { _: JsonElement? -> text(HttpStatus.NOT_FOUND, "Session not found $LEAKY_BODY") },
    "http 400" to { _: JsonElement? ->
        json(
            HttpStatus.BAD_REQUEST,
            """{"jsonrpc":"2.0","id":null,"error":{"code":-32000,"message":"No valid session ID provided"}}""",
        )
    },
    "json-rpc error" to { id: JsonElement? ->
        json(HttpStatus.OK, """{"jsonrpc":"2.0","id":$id,"error":{"code":-32001,"message":"Session has expired"}}""")
    },
    "sse error amid unrelated events" to { id: JsonElement? ->
        sse(
            """{"jsonrpc":"2.0","id":$id,"error":{"code":-32001,"message":"Session expired"}}""",
            """{"jsonrpc":"2.0","id":99,"result":{"content":[]}}""",
        )
    },
)

private fun text(status: Int, body: String) = CompactHttpReply(status, "text/plain", null, body)

private fun json(status: Int, body: String, sid: String? = null) =
    CompactHttpReply(status, "application/json", sid, body)

private fun sse(vararg events: String) =
    CompactHttpReply(
        HttpStatus.OK,
        "text/event-stream",
        null,
        events.joinToString("") { "event: message\ndata: $it\n\n" },
    )

/** One upstream request as the wire showed it. [stale] marks a tool call made with a session the upstream lost. */
private data class Call(
    val verb: String,
    val method: String?,
    val sid: String?,
    val auth: String?,
    val stale: Boolean,
) {
    val label get() = "${method ?: verb}:$sid"
}

/** A Streamable HTTP MCP server that answers from what it was sent; [restart] makes it lose every session. */
private class FakeUpstream(
    private val sessionId: (Int) -> String = { "up-$it" },
    private val rejection: (JsonElement?) -> CompactHttpReply = SESSION_LOST_ONCE.getValue("http 404"),
    private val rejectLive: Boolean = false,
    private val ackStatus: Int = HttpStatus.ACCEPTED,
    private val hook: suspend FakeUpstream.(Call) -> Unit = {},
) : CompactHttpExchange {
    val calls = CopyOnWriteArrayList<Call>()
    val live: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun count(method: String) = calls.count { it.method == method }

    fun restart() = live.clear()

    override suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): CompactHttpReply {
        val msg = body?.let { Json.parseToJsonElement(it).jsonObject }
        val rpc = JsonScalars.str(msg, "method")
        val sid = headers["Mcp-Session-Id"]
        val call = Call(method, rpc, sid, headers["Authorization"], stale = rpc == "tools/call" && sid !in live)
        calls += call
        hook(this, call)
        return answer(call, msg)
    }

    private fun answer(call: Call, msg: JsonObject?): CompactHttpReply {
        val id = msg?.get("id")
        return when {
            call.verb == "DELETE" -> closeSession(call.sid)
            call.method == "initialize" -> startSession(id)
            call.method == "notifications/initialized" -> text(ackStatus, "")
            call.method != "tools/call" -> text(HttpStatus.ACCEPTED, "")
            call.stale || rejectLive -> rejection(id)
            else -> toolResult(call.sid, id, JsonScalars.str(msg?.get("params")?.jsonObject, "name"))
        }
    }

    private fun closeSession(id: String?): CompactHttpReply {
        if (id != null) live.remove(id)
        return text(HttpStatus.ACCEPTED, "")
    }

    private fun startSession(id: JsonElement?): CompactHttpReply {
        val fresh = sessionId(count("initialize"))
        live += fresh
        return json(HttpStatus.OK, """{"jsonrpc":"2.0","id":$id,"result":{"capabilities":{}}}""", fresh)
    }

    private fun toolResult(sid: String?, id: JsonElement?, tool: String?) =
        json(
            HttpStatus.OK,
            """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"ok:$sid:$tool"}]}}""",
            sid,
        )
}

class McpCompactHttpUpstreamTest {
    private val logs = CopyOnWriteArrayList<String>()

    @Test
    fun `every form of lost upstream session recovers with one fresh handshake and one retry`() = runBlocking {
        for ((form, rejection) in SESSION_LOST_ONCE) {
            val upstream = FakeUpstream(rejection = rejection)
            val compact = compactHost(upstream)
            val sid = open(compact)
            assertTrue("ok:up-1:$TOOL" in call(compact, sid, 1).body.orEmpty(), form)
            upstream.restart()

            val reply = call(compact, sid, 2)

            assertEquals(HttpStatus.OK, reply.status, form)
            assertEquals(sid, reply.sessionId, form)
            assertTrue("ok:up-2:$TOOL" in reply.body.orEmpty(), "$form: ${reply.body}")
            assertEquals(
                listOf("tools/call:up-1", "initialize:null", "notifications/initialized:up-2", "tools/call:up-2"),
                upstream.calls.drop(2).map(Call::label),
                form,
            )
            assertTrue(upstream.calls.all { it.auth == BEARER }, form)
            assertTrue(logs.isEmpty(), "$form: $logs")
        }
    }

    @Test
    fun `an upstream that keeps rejecting is retried once per call even when callers race`() = runBlocking {
        val upstream = FakeUpstream(rejectLive = true, hook = bothFirstToolCallsTogether())
        val compact = compactHost(upstream)
        val sid = open(compact)

        val replies = concurrentCalls(compact, sid)

        assertTrue(replies.all { it.status == HttpStatus.SERVICE_UNAVAILABLE }, "$replies")
        assertEquals(2, upstream.count("initialize"), "one handshake at open, one shared re-initialization")
        assertEquals(4, upstream.count("tools/call"), "each caller tried, re-initialized or joined, and tried again")
        assertTrue(replies.none { LEAKY_BODY in it.body.orEmpty() }, "$replies")
        assertTrue(logs.none { LEAKY_BODY in it || "s3cret-token" in it || "up-" in it }, "$logs")
    }

    @Test
    fun `callers rejected together on a reused upstream session id re-initialize once`() = runBlocking {
        val upstream = FakeUpstream(sessionId = { "up-1" }, hook = bothFirstToolCallsTogether())
        val compact = compactHost(upstream)
        val sid = open(compact)
        upstream.restart()

        val replies = concurrentCalls(compact, sid)

        assertEquals(listOf(HttpStatus.OK, HttpStatus.OK), replies.map { it.status }, "$replies")
        assertTrue("ok:up-1:op_a" in replies[0].body.orEmpty(), "$replies")
        assertTrue("ok:up-1:op_b" in replies[1].body.orEmpty(), "$replies")
        assertEquals(2, upstream.count("initialize"), "the second caller reuses the first one's fresh session")
    }

    @Test
    fun `a session ended while it is being re-initialized stays ended`() = runBlocking {
        val reinitializing = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val upstream = FakeUpstream(
            hook = { call ->
                if (call.method == "initialize" && count("initialize") == 2) {
                    reinitializing.complete(Unit)
                    ended.await()
                }
            },
        )
        val compact = compactHost(upstream)
        val sid = open(compact)
        upstream.restart()

        val pending = async { call(compact, sid, 1) }
        reinitializing.await()
        assertTrue(compact.endSession(SERVER_NAME, sid))
        ended.complete(Unit)
        val reply = pending.await()

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, reply.status, "${reply.body}")
        assertEquals(1, upstream.count("tools/call"), "no retry on a session nobody holds")
        assertEquals("DELETE:up-2", upstream.calls.last().label, "the orphaned fresh session is closed")
        assertFalse("up-2" in upstream.live)
    }

    @Test
    fun `a fresh session whose handshake is not acknowledged is closed and never used`() = runBlocking {
        val upstream = FakeUpstream(ackStatus = HttpStatus.INTERNAL_SERVER_ERROR)
        val compact = compactHost(upstream)
        val sid = open(compact)
        upstream.restart()

        val reply = call(compact, sid, 1)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, reply.status, "${reply.body}")
        assertEquals(1, upstream.count("tools/call"), "nothing is sent on a session the upstream never acknowledged")
        assertEquals("DELETE:up-2", upstream.calls.last().label)
    }

    @Test
    fun `only the reply to the caller's own request can mark its session lost`() = runBlocking {
        val unrelated = """{"jsonrpc":"2.0","id":99,"error":{"code":-32001,"message":"Session expired"}}"""
        val ownResult = """{"jsonrpc":"2.0","id":1,"result":{"content":[]}}"""
        val ownToolError = """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"Tool exploded"}}"""
        for (answer in listOf(sse(ownResult, unrelated), json(HttpStatus.OK, ownToolError))) {
            val upstream = FakeUpstream(rejection = { answer }, rejectLive = true)
            val compact = compactHost(upstream)

            val reply = call(compact, open(compact), 1)

            assertEquals(HttpStatus.OK, reply.status)
            assertEquals(1, upstream.count("initialize"), "${reply.body}")
            assertEquals(1, upstream.count("tools/call"), "${reply.body}")
        }
    }

    private fun bothFirstToolCallsTogether(): suspend FakeUpstream.(Call) -> Unit {
        val together = CompletableDeferred<Unit>()
        return { call ->
            val n = count("tools/call")
            if (call.method == "tools/call" && n <= 2) {
                if (n == 2) together.complete(Unit)
                together.await()
            }
        }
    }

    private suspend fun concurrentCalls(compact: McpCompactHost, sid: String) = coroutineScope {
        val a = async { call(compact, sid, 10, "op_a") }
        val b = async { call(compact, sid, 11, "op_b") }
        listOf(a.await(), b.await())
    }

    private suspend fun open(compact: McpCompactHost) =
        checkNotNull(compact.post(SERVER_NAME, null, MCP_HOST_INIT).sessionId)

    private suspend fun call(compact: McpCompactHost, sid: String, id: Int, tool: String = TOOL) =
        compact.post(
            SERVER_NAME,
            sid,
            """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":{}}}""",
        )

    private fun compactHost(upstream: CompactHttpExchange): McpCompactHost {
        val entries = buildJsonObject {
            putJsonObject(SERVER_NAME) {
                put("type", "http")
                put("url", "http://127.0.0.1:7740/mcp")
                putJsonObject("headers") { put("Authorization", BEARER) }
            }
        }
        val sharing = McpSharing(
            enabled = true,
            exclude = emptySet(),
            endpointPrefix = "http://127.0.0.1:3096/mcp/",
            bearer = { "k-test" },
            isDirectory = DirectoryProbe { false },
        )
        return McpCompactHost(
            McpHost(sharing, GlobalMcpServers { entries }, log = LogSink {}),
            GlobalMcpServers { entries },
            LogSink { logs += it },
            upstream,
        )
    }
}
