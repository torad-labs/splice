// Two numbers a passthrough head carries across the wire, each through the real HeadServer and a real HTTP upstream:
// the effort a thinking budget becomes on a vendor's own rungs, and the cache write Claude Code is told of when the
// vendor reports it only by time to live.
package splice.head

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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.dialect.anthropic.PassthroughThinkingQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

private class RungHeadAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey("held-secret", "x-api-key", "")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** One turn: the request the vendor received, and the usage the client's closing frame carried. */
private data class CarriedTurn(val sent: JsonObject, val usage: JsonObject)

class HeadServerPassthroughBudgetAndUsageTest {

    @TempDir
    lateinit var tmp: Path

    private fun provider(quirks: PassthroughQuirks, port: Int) = PassthroughProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "rungs", label = "claude-rungs"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-rungs--",
                models = listOf(ModelEntry("rung-1", "Rung 1", contextWindow = 200_000)),
                defaultContextWindow = 200_000,
            ),
            pinnedModel = "rung-1",
            auth = RungHeadAuth(),
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:$port"),
            watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
        ),
        quirks = quirks,
    )

    private fun answer(usage: String): String =
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":$usage}}\n\n" +
            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0," +
            "\"content_block\":{\"type\":\"text\"}}\n\n" +
            "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0," +
            "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
            "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
            "event: message_delta\ndata: {\"type\":\"message_delta\"," +
            "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

    /** Sends one turn through a head of [quirks]; [extra] is added to the request, [usage] is the vendor's own. */
    private fun turn(
        quirks: PassthroughQuirks = PassthroughQuirks(providerTag = "claude-rungs"),
        extra: String = "",
        usage: String = """{"input_tokens":1}""",
    ): CarriedTurn {
        val received = AtomicReference<String>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/v1/messages") { ex ->
            received.set(ex.requestBody.readAllBytes().decodeToString())
            val body = answer(usage).toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        upstream.start()
        val head = HeadServer(
            provider = provider(quirks, upstream.address.port),
            listenPort = 0,
            deps = headDeps(tmp = tmp, upstream = UpstreamClient(totalTimeoutMs = 30_000)),
        )
        val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
        val reply = try {
            runBlocking {
                head.start()
                client.post("http://127.0.0.1:${head.port}/v1/messages") {
                    header("Content-Type", "application/json")
                    setBody(
                        """{"model":"claude-rungs--rung-1","stream":true,"max_tokens":64,""" +
                            """"messages":[{"role":"user","content":"hi"}]$extra}""",
                    )
                }.bodyAsText()
            }
        } finally {
            runBlocking { head.stop() }
            client.close()
            upstream.stop(0)
        }
        val closing = reply.lines().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
            .single { it["type"]?.jsonPrimitive?.content == "message_delta" }
        return CarriedTurn(Json.parseToJsonElement(received.get()).jsonObject, closing.getValue("usage").jsonObject)
    }

    private fun effortFor(budget: Int, rungs: List<String>): String {
        val quirks = PassthroughQuirks(
            providerTag = "claude-rungs",
            thinking = PassthroughThinkingQuirks(mapThinkingToAdaptive = true, effortRungs = rungs),
        )
        val sent = turn(quirks, ""","thinking":{"type":"enabled","budget_tokens":$budget}""").sent
        return sent.getValue("output_config").jsonObject.getValue("effort").jsonPrimitive.content
    }

    @Test
    fun `a thinking budget becomes one of the vendor's own rungs`() {
        assertEquals("high", effortFor(24_576, listOf("low", "high")), "the vendor has no max to be asked for")
        assertEquals("max", effortFor(24_576, listOf("low", "high", "max")))
        assertEquals("low", effortFor(8_192, listOf("low", "max")), "never a rung above the one the budget earns")
    }

    private fun cacheWrite(breakdown: String): String =
        turn(usage = """{"input_tokens":1,"cache_creation":$breakdown}""")
            .usage.getValue("cache_creation_input_tokens").jsonPrimitive.content

    @Test
    fun `a cache write reported only by time to live reaches the client as the exact count`() {
        assertEquals(
            "9007199254740998",
            cacheWrite("""{"ephemeral_5m_input_tokens":9007199254740993,"ephemeral_1h_input_tokens":5}"""),
        )
    }

    @Test
    fun `a breakdown that is no count of tokens is not reported as one`() {
        assertEquals("0", cacheWrite("""{"ephemeral_5m_input_tokens":12.7}"""))
        assertEquals(
            "0",
            cacheWrite(
                """{"ephemeral_5m_input_tokens":5000000000000000000,""" +
                    """"ephemeral_1d_input_tokens":4300000000000000000}""",
            ),
            "a sum past the largest count is no count either",
        )
    }
}
