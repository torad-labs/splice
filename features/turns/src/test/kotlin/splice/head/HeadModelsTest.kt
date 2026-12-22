// Legacy head GET /v1/models wire contract: serves both Anthropic and OpenAI list shapes via ModelListWire, reading
// from the daemon's published catalog when wired and falling back to the head's own live catalog otherwise.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.DiscoveredModel
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelListWire
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

internal class HeadModelsTest {
    @Test
    fun `standalone head models list carries both Anthropic and OpenAI shapes with published metadata`(
        @TempDir tmp: Path,
    ) = runTest {
        val page = fetchModels(tmp, standaloneCatalog())
        assertEquals("list", page.str("object"))
        assertEquals(JsonPrimitive(false), page["has_more"])
        assertEquals("claude-codex--gpt-5.6-sol", page.str("first_id"))
        assertEquals("claude-codex--gpt-5.4", page.str("last_id"))

        val rows = page.getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("claude-codex--gpt-5.6-sol", "claude-codex--gpt-5.4"), rows.map { it.str("id") })
        val sol = rows[0]
        assertEquals("model", sol.str("type"))
        assertEquals("model", sol.str("object"))
        assertEquals("Sol", sol.str("display_name"))
        assertEquals("Flagship", sol.str("description"))
        assertEquals("vendor-org", sol.str("owned_by"))
        assertEquals(1700000000L, sol.getValue("created").jsonPrimitive.long)
        assertEquals("2023-11-14T22:13:20Z", sol.str("created_at"))

        val fallback = rows[1]
        assertEquals("codex", fallback.str("owned_by"))
        assertTrue(fallback.getValue("created").jsonPrimitive.long > 0)
        assertTrue(Instant.parse(fallback.str("created_at")).epochSecond > 0)
    }

    @Test
    fun `wired published catalog overrides standalone catalog fallback on GET v1 models`(
        @TempDir tmp: Path,
    ) = runTest {
        val wire = ModelListWire()
        val published = wire.page(
            listOf(
                wire.row(
                    buildJsonObject {
                        put("id", "claude-codex--published-only")
                        put("display_name", "Published Only")
                        put("description", "From published catalog")
                    },
                    owner = "codex",
                ),
            ),
        )
        val page = fetchModels(tmp, standaloneCatalog(), HeadModels { published })
        assertEquals(published, page)
    }

    private fun standaloneCatalog(): ModelCatalog {
        val source = buildJsonObject {
            put("created", 1700000000L)
            put("owned_by", "vendor-org")
        }
        return ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(
                ModelEntry(
                    id = "gpt-5.6-sol",
                    label = "Sol",
                    contextWindow = 272_000,
                    listed = DiscoveredModel(
                        id = "gpt-5.6-sol",
                        label = "Sol",
                        runtimeMetadata = ModelRuntimeMetadata(
                            listing = ModelListing(description = "Flagship", source = source),
                        ),
                    ),
                ),
                ModelEntry(id = "gpt-5.4", label = "GPT 5.4", contextWindow = 200_000),
            ),
            defaultContextWindow = 272_000,
            pinnedModel = "gpt-5.6-sol",
        )
    }

    private suspend fun fetchModels(tmp: Path, catalog: ModelCatalog, models: HeadModels? = null): JsonObject {
        val provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "Codex"),
                catalog = catalog,
                pinnedModel = "gpt-5.6-sol",
                auth = HeadModelsAuth(),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:1/responses"),
                watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        )
        val head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(tmp, upstream = UpstreamClient(totalTimeoutMs = 30_000), log = {}),
            models = models,
        )
        head.start()
        return HttpClient(CIO).use { client ->
            try {
                val raw = client.get("http://127.0.0.1:${head.port}/v1/models") {
                    bearerAuth("test-inference-token")
                }.bodyAsText()
                Json.parseToJsonElement(raw).jsonObject
            } finally {
                head.stop()
            }
        }
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

private class HeadModelsAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-test", "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}
