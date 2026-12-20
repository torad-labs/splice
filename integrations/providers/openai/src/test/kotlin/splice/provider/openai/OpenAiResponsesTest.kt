// NEW: openai-platform provider — proves the openai-responses dialect is reused across a THIRD
// auth/quirk profile (api-key, no account header, summary supported). A real turn through a
// HeadServer wired with OpenAiResponsesProvider against the shared Responses mock upstream.
package splice.provider.openai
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
import splice.core.budget.NoHeadBudget
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.MockChatGptUpstream
import splice.head.awaitListening
import splice.head.compact.CompactStats
import splice.head.compact.ShadowClassifier
import splice.head.compaction.FileCompactionRecordings
import splice.head.perf.PerfStats
import splice.head.turn.LiveTurns
import splice.head.usage.UsageStore
import splice.storage.model.ClientWindows
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.credentials.ApiKeyAuthProvider
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenAiResponsesTest {

    private val mock = MockChatGptUpstream()
    private val client = HttpClient(CIO) {
        defaultRequest { bearerAuth("test-inference-token") }
    }
    private val port: Int get() = head.port
    private lateinit var head: HeadServer

    @BeforeAll
    fun setUp(@TempDir tmp: Path) = runBlocking {
        val provider = OpenAiResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "openai", label = "openai"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-openai--",
                    models = listOf(ModelEntry("gpt-5-pro", "GPT-5 Pro", contextWindow = 400_000)),
                    defaultContextWindow = 400_000,
                ),
                pinnedModel = "gpt-5-pro",
                auth = ApiKeyAuthProvider("OPENAI_API_KEY", envReader = { "sk-openai-key-abcdef" }),
                locations = ProviderLocations(baseUrl = mock.baseUrl),
                watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        )
        head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = testDeps(tmp),
        )
        head.start()
        awaitListening(port)
    }

    @AfterAll
    fun tearDown() = runBlocking {
        head.stop()
        client.close()
        mock.stop()
    }

    @Test
    fun `openai-platform serves a real turn via the shared Responses dialect - api-key, no account header`() =
        runBlocking {
            val sse = client.post("http://127.0.0.1:$port/v1/messages") {
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"claude-openai--gpt-5-pro","stream":true,"max_tokens":9600,
                    "system":"You are a test. SCENARIO:basic",
                    "tools":[{"name":"lookup","description":"Look up a record","strict":true,
                    "input_schema":{"type":"object","properties":{"id":{"type":"string"}},
                    "required":["id"],"additionalProperties":false}}],
                    "tool_choice":{"type":"tool","name":"lookup","disable_parallel_tool_use":true},
                    "messages":[{"role":"user","content":"go"}]}""",
                )
            }.bodyAsText()
            assertTrue(sse.contains("ok after auth"))
            assertTrue(sse.contains("event: message_stop"))
            val upstream = Json.parseToJsonElement(mock.upstreamBodies.last().second).jsonObject
            val tool = upstream["tools"]!!.jsonArray.single().jsonObject
            assertEquals("true", tool["strict"]?.jsonPrimitive?.content)
            assertEquals("9600", upstream["max_output_tokens"]?.jsonPrimitive?.content)
            assertEquals("function", tool["type"]?.jsonPrimitive?.content)
            val choice = upstream["tool_choice"]!!.jsonObject
            assertEquals("function", choice["type"]?.jsonPrimitive?.content)
            assertEquals("lookup", choice["name"]?.jsonPrimitive?.content)
            assertEquals("false", upstream["parallel_tool_calls"]?.jsonPrimitive?.content)
            assertTrue(
                upstream["input"]!!.jsonArray.none {
                    it.jsonObject["type"]?.jsonPrimitive?.content == "additional_tools"
                },
            )
            // api key rode as the bearer; NO ChatGPT-Account-ID header (openai platform, not ChatGPT)
            assertTrue(mock.upstreamAuths.any { it.second == "Bearer sk-openai-key-abcdef" })
            assertEquals("basic" to null, mock.upstreamAccountIds.last())
        }
}

/** A LOCAL mirror of the :daemon-head fixture (campaign/v4105/HeadDepsFixture.kt), because that is in
 *  another module test source set and this module cannot see it. Small on purpose: this module has
 *  exactly one head shape, so there is nothing here to share with a second rig. */
private fun testDeps(tmp: java.nio.file.Path): HeadDeps = HeadDeps(
    traffic = HeadDeps.HeadTraffic(
        upstream = UpstreamClient(30_000),
        gate = InflightGate({ 0 }),
        liveTurns = LiveTurns(),
    ),
    tokens = HeadDeps.HeadTokens(turnKey = { "test-inference-token" }, managementKey = { "test-operator-token" }),
    log = {},
    stores = HeadDeps.HeadStores(
        usageStore = UsageStore(tmp.resolve("u.json"), tmp.resolve("r.json")),
        perfStats = PerfStats(tmp.resolve("p.jsonl")),
        economicsStore = null,
        compaction = HeadDeps.HeadCompaction(
            compactStats = CompactStats(tmp.resolve("c.jsonl")),
            compactionRecordings = FileCompactionRecordings(tmp.resolve("compactions"), log = {}),
        ),
        shadow = ShadowClassifier(log = {}),
        clientWindows = ClientWindows(),
        captures = HeadDeps.HeadCaptures(wireTap = null, trace = null),
    ),
    quotaBundle = HeadDeps.HeadQuota(null, null, emptyMap(), NoHeadBudget, HeadDeps.CredentialAccountNames { null }),
    seams = HeadDeps.HeadSeams(),
    policy = HeadDeps.HeadPolicy(),
)
