// A caller's output schema on a Grok head, through the real HeadServer and an HTTP upstream. xAI's strict mode refuses
// a circular $ref, so a schema that reaches itself goes as written with strict false, wherever the circle closes.
package splice.provider.grok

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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.MockChatGptUpstream
import splice.head.awaitListening
import splice.head.headDeps
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GrokCircularSchemaTest {
    private val mock = MockChatGptUpstream()
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private lateinit var head: HeadServer

    @BeforeAll
    fun setUp(@TempDir tmp: Path) = runBlocking {
        val provider = GrokProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "grok", label = "grok"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-grok--",
                    models = listOf(ModelEntry("grok-4.5", "Grok 4.5", contextWindow = 1_000_000)),
                    defaultContextWindow = 1_000_000,
                ),
                pinnedModel = "grok-4.5",
                auth = ApiKeyAuthProvider("XAI_API_KEY", envReader = { "xai-test-key" }),
                locations = ProviderLocations(baseUrl = mock.baseUrl),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", null),
        )
        head = HeadServer(provider = provider, listenPort = 0, deps = headDeps(tmp))
        head.start()
        awaitListening(head.port)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        head.stop()
        client.close()
        mock.stop()
    }

    /** The text format the backend is sent for a caller's [schema]. */
    private suspend fun formatFor(schema: String): JsonObject {
        client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-grok--grok-4.5","stream":true,"max_tokens":64,""" +
                    """"output_config":{"format":{"type":"json_schema","schema":$schema}},""" +
                    """"messages":[{"role":"user","content":"SCENARIO:basic"}]}""",
            )
        }.bodyAsText()
        val sent = Json.parseToJsonElement(mock.upstreamBodies.last().second).jsonObject
        return sent.getValue("text").jsonObject.getValue("format").jsonObject
    }

    private fun assertSentAsWritten(schema: String) = runBlocking {
        val format = formatFor(schema)
        assertEquals("false", format["strict"].toString(), "xAI refuses a circular reference under strict")
        assertEquals(Json.parseToJsonElement(schema), format["schema"])
    }

    @Test
    fun `a definition that refers back to the root is circular`() = assertSentAsWritten(
        """{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/Node"}},"${'$'}defs":{"Node":""" +
            """{"type":"object","properties":{"parent":{"${'$'}ref":"#"}}}}}""",
    )

    @Test
    fun `two definitions of one name in different tables do not hide a circle between them`() = assertSentAsWritten(
        """{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/Node"}},""" +
            """"${'$'}defs":{"Node":{"type":"object","properties":{"next":{"${'$'}ref":"#/definitions/Node"}}}},""" +
            """"definitions":{"Node":{"type":"object","properties":{"back":{"${'$'}ref":"#/${'$'}defs/Node"}}}}}""",
    )

    @Test
    fun `a chain of definitions that ends keeps strict`() = runBlocking {
        val format = formatFor(
            """{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/Node"}},""" +
                """"${'$'}defs":{"Node":{"type":"object",""" +
                """"properties":{"leaf":{"${'$'}ref":"#/definitions/Node"}}}},""" +
                """"definitions":{"Node":{"type":"object","properties":{"name":{"type":"string"}}}}}""",
        )
        assertEquals("true", format["strict"].toString())
    }
}
