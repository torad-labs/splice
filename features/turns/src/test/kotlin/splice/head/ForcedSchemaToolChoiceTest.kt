// A schema-only turn on the Codex head: the answer comes back as text in the caller's schema, so the model may call no
// tool, a tool the conversation added in a system message included. That tool is still declared in the history the
// request carries, so only the request's tool choice keeps the model from calling it.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
import splice.provider.codex.CodexProvider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val MODEL = "gpt-5.5"

private class ForcedSchemaAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-schema", "acct-schema")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

class ForcedSchemaToolChoiceTest(@param:TempDir private val root: Path) {

    @Test
    fun `a forced schema turn lets the model call no tool the conversation added`() = runBlocking {
        val sent = sentUpstream()

        val declared = sent.getValue("input").jsonArray.map { it.jsonObject }
            .single { it["type"] == JsonPrimitive("additional_tools") }
            .getValue("tools").jsonArray.map { it.jsonObject["name"] }
        assertEquals(listOf(JsonPrimitive("lookup")), declared, "the history still declares the added tool")
        assertEquals(JsonPrimitive("none"), sent["tool_choice"])
        val format = sent.getValue("text").jsonObject.getValue("format").jsonObject
        assertEquals(JsonPrimitive("json_schema"), format["type"])
    }

    private suspend fun sentUpstream(): JsonObject {
        val upstream = MockChatGptUpstream()
        val head = HeadServer(provider = provider(upstream.baseUrl), listenPort = 0, deps = headDeps(root))
        val client = HttpClient(CIO)
        try {
            head.start()
            awaitListening(head.port)
            val answer = client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                setBody(REQUEST)
            }.bodyAsText()
            assertTrue(answer.contains("message_stop"), answer)
            return Json.parseToJsonElement(upstream.upstreamBodies.single().second).jsonObject
        } finally {
            head.stop()
            client.close()
            upstream.stop()
        }
    }

    private fun provider(baseUrl: String) = CodexProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "codex", label = "claudex"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                models = listOf(ModelEntry(MODEL, MODEL, contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            ),
            pinnedModel = MODEL,
            auth = ForcedSchemaAuth(),
            locations = ProviderLocations(baseUrl = baseUrl),
            watchdog = WatchdogBudget(20.seconds, 20.seconds, 30.seconds),
        ),
        reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
    )
}

private const val REQUEST = """{"model":"claude-codex--$MODEL","stream":true,"max_tokens":1024,
    "system":"You are a test. SCENARIO:basic",
    "tools":[{"name":"StructuredOutput","input_schema":{"type":"object","properties":{"ok":{"type":"boolean"}},
      "required":["ok"],"additionalProperties":false}}],
    "tool_choice":{"type":"tool","name":"StructuredOutput"},
    "messages":[
      {"role":"user","content":"Start."},
      {"role":"system","content":[{"type":"tool_addition","tool":{"type":"tool_definition","definition":{
        "name":"lookup","description":"Find a record","input_schema":{"type":"object","properties":{}}}}}]},
      {"role":"user","content":"Is it done?"}]}"""
