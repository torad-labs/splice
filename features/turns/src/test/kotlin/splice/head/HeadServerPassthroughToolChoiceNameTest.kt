// A client that forces one tool by name on a head whose upstream caps tool names, through the real HeadServer and a
// real HTTP upstream. The head shortens the tool's declaration, so the choice has to name the tool as it was offered:
// the upstream here refuses a choice that names no offered tool, as the vendor's does.
package splice.head

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.dialect.anthropic.PassthroughRequestQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** The upstream's cap on a tool name, and a name Claude Code sends past it. */
private const val NAME_CAP = 64
private const val LONG_TOOL = "mcp__plugin_desktop-commander_desktop-commander__read_process_output"

private class CappedHeadAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey("held-secret", "x-api-key", "")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerPassthroughToolChoiceNameTest {

    private val received = CopyOnWriteArrayList<JsonObject>()
    private val upstream: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private lateinit var head: HeadServer

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        upstream.createContext("/v1/messages") { answer(it) }
        upstream.start()
        val provider = PassthroughProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "capped", label = "claude-capped"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-capped--",
                    models = listOf(ModelEntry("capped-1", "Capped 1", contextWindow = 200_000)),
                    defaultContextWindow = 200_000,
                ),
                pinnedModel = "capped-1",
                auth = CappedHeadAuth(),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            quirks = PassthroughQuirks(
                providerTag = "claude-capped",
                request = PassthroughRequestQuirks(toolNameCap = NAME_CAP),
            ),
        )
        head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(tmp = tmp, upstream = UpstreamClient(totalTimeoutMs = 30_000)),
        )
        runBlocking { head.start() }
    }

    @AfterAll
    fun tearDown() {
        runBlocking { head.stop() }
        upstream.stop(0)
        client.close()
    }

    /** The vendor's answer: a 400 for a choice that names no offered tool, else a call to the chosen tool. */
    private fun answer(exchange: HttpExchange) {
        val request = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
        received += request
        val offered = request.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        val chosen = request.getValue("tool_choice").jsonObject.getValue("name").jsonPrimitive.content
        val (status, type, body) = if (chosen in offered) {
            Triple(200, "text/event-stream", callTo(chosen))
        } else {
            val refusal = """{"type":"error","error":{"type":"invalid_request_error",""" +
                """"message":"tool_choice.name: no tool named '$chosen' is offered"}}"""
            Triple(400, "application/json", refusal)
        }
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun callTo(tool: String): String =
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n" +
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0," +
            "\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"$tool\",\"input\":{}}}\n\n" +
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0," +
            "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"pid\\\":7}\"}}\n\n" +
            "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\"," +
            "\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":1}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

    @Test
    fun `a tool chosen by a name past the cap is called, and the client gets its own name back`() = runBlocking {
        val reply = client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "sess-tool-choice")
            setBody(
                """{"model":"claude-capped--capped-1","stream":true,"max_tokens":64,""" +
                    """"messages":[{"role":"user","content":"read the process output"}],""" +
                    """"tools":[{"name":"$LONG_TOOL","description":"Read output",""" +
                    """"input_schema":{"type":"object"}}],""" +
                    """"tool_choice":{"type":"tool","name":"$LONG_TOOL","disable_parallel_tool_use":true}}""",
            )
        }.bodyAsText()

        val sent = received.single()
        val offered = sent.getValue("tools").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content
        assertEquals(NAME_CAP, offered.length, "the declaration was shortened to the cap")
        assertEquals(
            """{"type":"tool","name":"$offered","disable_parallel_tool_use":true}""",
            sent.getValue("tool_choice").toString(),
            "the choice names the tool as it was offered and keeps its other fields",
        )
        assertTrue(reply.contains(""""type":"tool_use""""), "the upstream called the chosen tool: $reply")
        assertTrue(reply.contains(""""name":"$LONG_TOOL""""), "the client gets the call under the name it sent: $reply")
    }
}
