// A stream that dies after a whole tool call ends the client's turn clean, and the head's health still counts the
// provider's failure: a provider that breaks its answers must not read as healthy because the client could go on.
package splice.head.round

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.TestResponsesProvider
import splice.head.headDeps
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private val TOOL_CALL_THEN_FAILURE = listOf(
    """{"type":"response.output_item.added","output_index":0,""" +
        """"item":{"type":"function_call","call_id":"call_cut","name":"get_thing"}}""",
    """{"type":"response.function_call_arguments.delta","output_index":0,"delta":"{\"a\":1}"}""",
    """{"type":"response.function_call_arguments.done","output_index":0}""",
    """{"type":"response.output_item.done","output_index":0}""",
    """{"type":"response.failed","response":{"error":{"code":"server_error","message":"synthetic failure"}}}""",
).joinToString("") { "data: $it\n\n" }

private class ToolCutAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("synthetic-token")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")
}

class ToolCutHealthTest {
    private val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(TOOL_CALL_THEN_FAILURE.toByteArray()) }
        }
        start()
    }

    private fun head(tmp: Path): HeadServer = HeadServer(
        provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "synthetic", label = "Synthetic"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-synthetic--",
                    models = listOf(ModelEntry("synthetic-model", "Synthetic", contextWindow = 272_000)),
                    defaultContextWindow = 272_000,
                ),
                pinnedModel = "synthetic-model",
                auth = ToolCutAuth(),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
                watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        ),
        listenPort = 0,
        deps = headDeps(tmp),
    )

    @Test
    fun `a failure after a whole tool call counts against the provider though the turn ends clean`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val head = head(tmp)
        val client = HttpClient(CIO)
        try {
            head.start()

            val answer = client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"claude-synthetic--synthetic-model","stream":true,"max_tokens":64,""" +
                        """"tools":[{"name":"get_thing","input_schema":{"type":"object"}}],""" +
                        """"messages":[{"role":"user","content":"synthetic request"}]}""",
                )
            }.bodyAsText()

            assertTrue("\"stop_reason\":\"tool_use\"" in answer, answer)
            assertEquals(1L, head.healthSnapshot().providerErrors, "the provider's one failure")
            assertEquals(0L, head.healthSnapshot().localOriginErrors, "nothing failed on this side")
        } finally {
            head.stop()
            client.close()
            upstream.stop(0)
        }
    }
}
