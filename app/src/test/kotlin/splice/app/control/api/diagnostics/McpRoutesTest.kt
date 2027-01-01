package splice.app.control.api.diagnostics

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readLine
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlRuntime
import splice.app.control.ControlServer
import splice.app.control.controlServerFor
import splice.app.control.startListening
import splice.client.mcp.GlobalMcpServersReader
import splice.client.mcp.McpAccessKey
import splice.client.mcp.PluginInlineReader
import splice.client.mcp.PluginMcpJsonReader
import splice.client.mcp.ProjectMcpServersReader
import splice.client.mcp.RepoMcpJsonReader
import splice.control.mcp.FakeMcpServer
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpGlobalPlan
import splice.core.mcp.McpInventory
import splice.core.mcp.McpSharing
import splice.core.mcp.McpSourceKind
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** The HTTP face of shared MCP hosting: bearer-guarded, session header on initialize, JSON answers, an SSE answer to a
 *  tool call that takes long, an SSE notification stream on GET, DELETE ends the session. The child is the same
 *  scripted server McpHostTest uses (FakeMcpServer). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpRoutesTest {

    // The server binds port 0 and reports what it got: no leased port can be taken before the bind.
    private val port: Int get() = control.listeningPort
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var control: ControlServer
    private lateinit var key: String
    private lateinit var generatedConfig: String
    private lateinit var host: McpHost

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        val global = buildJsonObject { put("fake", FakeMcpServer.entry()) }
        // The endpoint prefix is only the URL a generated client config would dial, and nothing in
        // this file dials it (the tests reach the routes on the bound port directly). It is built
        // before the server exists, so it cannot name the port the server has not bound yet.
        val sharing = McpSharing(
            true,
            emptySet(),
            "http://127.0.0.1:0/mcp/",
            McpAccessKey(stateDir = paths.stateDir, source = mgmt::get),
            DirectoryProbe { false },
        )
        generatedConfig = sharing.plan(global).rewritten.toString()
        // V4-146: the five-kind census wired end to end — a temp home carrying the SAME servers as
        // [global], so /api/mcp's "sources" section can be asserted against a real HTTP round trip
        // rather than only unit-tested against McpInventory directly (see mcp/McpInventoryTest.kt).
        val censusHome = tmp.resolve("census-home")
        Files.createDirectories(censusHome)
        censusHome.resolve(".claude.json").writeText("""{"mcpServers":$global}""")
        val inventory = McpInventory(
            readers = mapOf(
                McpSourceKind.GLOBAL to GlobalMcpServersReader(censusHome),
                McpSourceKind.PROJECT to ProjectMcpServersReader(censusHome),
                McpSourceKind.REPO to RepoMcpJsonReader(censusHome),
                McpSourceKind.PLUGIN_MCP_JSON to PluginMcpJsonReader(censusHome),
                McpSourceKind.PLUGIN_INLINE to PluginInlineReader(censusHome),
            ),
            canonicalGlobalFile = censusHome.resolve(".claude.json"),
            canonicalPlan = McpGlobalPlan { sharing.plan(global) },
            materializedHomes = emptySet(),
        )
        host = McpHost(sharing, { global }, log = { }, inventory = inventory)
        control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            runtime = ControlRuntime(mcpHost = host),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        // routed and bound before it returns: Ktor's default SEQUENTIAL startup (V4-139)
        runBlocking { control.startListening() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    private suspend fun post(
        body: String,
        session: String? = null,
        bearer: String? = key,
        accept: String = ACCEPT_BOTH,
    ) = client.post("http://127.0.0.1:$port/mcp/fake") {
        bearer?.let { header("Authorization", "Bearer $it") }
        session?.let { header("Mcp-Session-Id", it) }
        header("Accept", accept)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    @Test
    fun `initialize needs the bearer and mints a session, calls answer as json, delete ends it`() = runBlocking {
        assertEquals(HttpStatusCode.Unauthorized, post(INIT_MSG, bearer = null).status)
        val init = post(INIT_MSG)
        assertEquals(HttpStatusCode.OK, init.status, init.bodyAsText())
        val session = checkNotNull(init.headers["Mcp-Session-Id"])
        assertEquals("1", json.parseToJsonElement(init.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Accepted, post(INITIALIZED_MSG, session).status)
        val list = post(LIST_MSG, session)
        assertEquals(HttpStatusCode.OK, list.status)
        assertTrue(list.bodyAsText().contains("\"echo\""), list.bodyAsText())
        // V4-148: over HTTP too, an id the host does not know is adopted rather than refused; the
        // DELETEd session below is what still answers 404, because end means ended.
        assertEquals(HttpStatusCode.OK, post(LIST_MSG, "nope").status)
        val status = client.get("http://127.0.0.1:$port/api/mcp") {
            header("Authorization", "Bearer $key")
        }.bodyAsText()
        assertTrue(status.contains("\"hosted\":true"), status)
        // V4-146: the census section rides along on the same never-cached /api/mcp payload,
        // additive to the "hosting"/"servers" shape FEATURES.md §6 already documents.
        val sources = json.parseToJsonElement(status).jsonObject["sources"]!!.jsonObject
        assertTrue(
            sources["servers"]!!.toString().contains("\"name\":\"fake\""),
            "the canonical home's own server should show up dispositioned in the census: $sources",
        )
        val wrongVersion = client.delete("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("MCP-Protocol-Version", "2024-11-05")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongVersion.status)
        assertEquals(HttpStatusCode.OK, post(LIST_MSG, session).status, "a refused DELETE ends nothing")
        val del = client.delete("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("MCP-Protocol-Version", "2025-11-25")
        }
        assertEquals(HttpStatusCode.OK, del.status)
        assertEquals(HttpStatusCode.NotFound, post(LIST_MSG, session).status)
        assertEquals(HttpStatusCode.NotFound, post(NOTIFY_MSG, session).status, "a refused call keeps its status")
        // Ended session + the old negotiated version on GET and DELETE: 404, never 400.
        val gone = client.get("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("MCP-Protocol-Version", "2025-11-25")
        }
        assertEquals(HttpStatusCode.NotFound, gone.status)
        val again = client.delete("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("MCP-Protocol-Version", "2025-11-25")
        }
        assertEquals(HttpStatusCode.NotFound, again.status)
    }

    @Test
    fun `MCP scoped bearer connects without granting management access`() = runBlocking {
        val scoped = McpAccessKey { key }()
        val headers = json.parseToJsonElement(generatedConfig).jsonObject["fake"]!!.jsonObject["headers"]!!.jsonObject
        assertEquals("Bearer $scoped", headers["Authorization"]!!.jsonPrimitive.content)
        assertFalse(generatedConfig.contains(key), "generated MCP config must not contain the management secret")
        assertEquals(HttpStatusCode.OK, post(INIT_MSG, bearer = scoped).status)
        val management = client.get("http://127.0.0.1:$port/api/mcp") {
            header("Authorization", "Bearer $scoped")
        }
        assertEquals(HttpStatusCode.Unauthorized, management.status)
        assertEquals(HttpStatusCode.OK, post(INIT_MSG).status, "existing management clients keep access")
    }

    @Test
    fun `a tool call that keeps its client waiting is answered as a stream before it ends`() = runBlocking {
        val session = checkNotNull(post(INIT_MSG).headers["Mcp-Session-Id"])
        client.preparePost("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("Accept", ACCEPT_BOTH)
            contentType(ContentType.Application.Json)
            setBody(HELD_MSG)
        }.execute { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers["Content-Type"].orEmpty().startsWith("text/event-stream"))
            val body = response.bodyAsChannel()
            assertEquals(": ping", withTimeout(STREAM_WAIT_MS) { body.readLine() })
            // the server answers this one after the held call, so it waits too; its client takes no stream
            val whole = async { post(ECHO_MSG, session, accept = "application/json") }
            assertEquals(HttpStatusCode.Accepted, post(FakeMcpServer.RELEASE, session).status)
            val rest = mutableListOf<String>()
            while (true) rest += withTimeout(STREAM_WAIT_MS) { body.readLine() } ?: break
            val answer = json.parseToJsonElement(rest.last { it.startsWith("data: ") }.removePrefix("data: "))
            assertEquals("6", answer.jsonObject["id"]!!.jsonPrimitive.content)
            assertTrue(answer.toString().contains("echo=held"), "$answer")
            val single = whole.await()
            assertTrue(single.headers["Content-Type"].orEmpty().startsWith("application/json"))
            assertTrue(single.bodyAsText().contains("echo=whole"), single.bodyAsText())
        }
    }

    @Test
    fun `a tool call's progress comes in its own answer`() = runBlocking {
        val session = checkNotNull(post(INIT_MSG).headers["Mcp-Session-Id"])
        val reply = post(PROGRESS_MSG, session)
        assertTrue(reply.headers["Content-Type"].orEmpty().startsWith("text/event-stream"))
        val events = reply.bodyAsText().lines().filter { it.startsWith("data: ") }
        assertEquals(2, events.size, events.toString())
        assertTrue(events[0].contains("notifications/progress") && events[0].contains("\"t-9\""), events[0])
        assertTrue(events[1].contains("\"id\":9"), events[1])
    }

    @Test
    fun `get streams the child's notifications as sse events`() = runBlocking {
        val session = checkNotNull(post(INIT_MSG).headers["Mcp-Session-Id"])
        client.prepareGet("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            header("Mcp-Session-Id", session)
            header("Accept", "text/event-stream")
        }.execute { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers["Content-Type"].orEmpty().startsWith("text/event-stream"))
            val body = response.bodyAsChannel()
            assertEquals(": open", withTimeout(STREAM_WAIT_MS) { body.readLine() })
            post(NOTIFY_MSG, session)
            val lines = mutableListOf<String>()
            while (lines.none { it.startsWith("data: ") } && lines.size < MAX_SSE_LINES) {
                lines += withTimeout(STREAM_WAIT_MS) { body.readLine() } ?: break
            }
            assertTrue(lines.any { it.startsWith("data: ") && it.contains("list_changed") }, lines.toString())
        }
        val unknown = client.get("http://127.0.0.1:$port/mcp/fake") {
            header("Authorization", "Bearer $key")
            // named by no request before this one: a POST adopts an unknown id, so an id used there is known here
            header("Mcp-Session-Id", "never-adopted")
        }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
    }
}

private const val STREAM_WAIT_MS = 5_000L
private const val MAX_SSE_LINES = 6
private const val ACCEPT_BOTH = "application/json, text/event-stream"
private const val HELD_MSG =
    """{"jsonrpc":"2.0","id":6,"method":"tools/call",""" +
        """"params":{"name":"echo","arguments":{"op":"slow","text":"held"}}}"""
private const val ECHO_MSG =
    """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"echo","arguments":{"text":"whole"}}}"""
private const val PROGRESS_MSG =
    """{"jsonrpc":"2.0","id":9,"method":"tools/call",""" +
        """"params":{"name":"echo","_meta":{"progressToken":"t-9"},"arguments":{"op":"progress"}}}"""
private const val INITIALIZED_MSG = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
private const val LIST_MSG = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
private const val NOTIFY_MSG =
    """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"echo","arguments":{"op":"notify"}}}"""
private const val INIT_MSG =
    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
        """"capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""
