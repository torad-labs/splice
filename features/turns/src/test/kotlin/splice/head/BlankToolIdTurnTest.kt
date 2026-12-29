// NEW: an answer that ends on tool calls tells the console which calls the client is running. A provider's blank call
// id names none, and spaces used to be reported as one, so the console held a call no result could ever close.
package splice.head

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.client.SESSION_HEADER
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.session.HeadEvents
import splice.core.session.NoHeadEvents
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "session-blank-tool-id"
private const val CALLED = "toolu_named"

class BlankToolIdTurnTest {
    @Test
    fun `a tool call with a blank id is not reported as one the client runs`(@TempDir tmp: Path) = runBlocking {
        val opened = CompletableDeferred<Pair<String, List<String>>>()
        val events = object : HeadEvents by NoHeadEvents {
            override fun toolsOpened(session: String, toolUseIds: List<String>) {
                opened.complete(session to toolUseIds)
            }
        }
        val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/messages") { request ->
                request.requestBody.use { it.readBytes() }
                request.responseHeaders.add("Content-Type", "text/event-stream")
                val bytes = TWO_CALLS.toByteArray()
                request.sendResponseHeaders(200, bytes.size.toLong())
                request.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val providerClient = HttpClient(CIO)
        val client = HttpClient(CIO)
        val head = HeadServer(
            passthrough(provider.address.port),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000, client = providerClient),
                seams = HeadDeps.HeadSeams(reports = HeadDeps.HeadReports(events = events)),
            ),
        )
        head.start()
        try {
            client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header(SESSION_HEADER, SESSION)
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"synthetic--model","stream":true,"max_tokens":16,""" +
                        """"messages":[{"role":"user","content":"synthetic"}]}""",
                )
            }.bodyAsText()

            assertEquals(SESSION to listOf(CALLED), withTimeout(10.seconds) { opened.await() })
        } finally {
            head.stop()
            client.close()
            providerClient.close()
            provider.stop(0)
        }
    }

    private fun passthrough(port: Int) = PassthroughProvider(
        ProviderTuning(
            name = ProviderName(key = "synthetic", label = "synthetic"),
            catalog = ModelCatalog(
                discoveryPrefix = "synthetic--",
                models = listOf(ModelEntry("model", "Synthetic", contextWindow = 200_000)),
                defaultContextWindow = 200_000,
            ),
            pinnedModel = "model",
            auth = ToolIdLogin,
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:$port"),
            watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
        ),
        PassthroughQuirks(providerTag = "synthetic"),
    )
}

private object ToolIdLogin : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("synthetic-token", "synthetic-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
}

private val TWO_CALLS = listOf(
    """{"type":"message_start","message":{"id":"msg_synthetic","type":"message",""" +
        """"role":"assistant","model":"model","usage":{"input_tokens":1,"output_tokens":0}}}""",
    """{"type":"content_block_start","index":0,""" +
        """"content_block":{"type":"tool_use","id":"   ","name":"Read","input":{}}}""",
    """{"type":"content_block_stop","index":0}""",
    """{"type":"content_block_start","index":1,""" +
        """"content_block":{"type":"tool_use","id":"$CALLED","name":"Read","input":{}}}""",
    """{"type":"content_block_stop","index":1}""",
    """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":1}}""",
    """{"type":"message_stop"}""",
).joinToString("\n\n", postfix = "\n\n") { event ->
    val kind = event.substringAfter("\"type\":\"").substringBefore('"')
    "event: $kind\ndata: $event"
}
