package splice.app.desktop

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.catalog.CatalogBuild
import splice.app.desktop.catalog.CatalogFile
import splice.app.desktop.catalog.CatalogModel
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DesktopModelSettings
import splice.app.desktop.catalog.DoorCatalog
import splice.app.desktop.catalog.DoorModel
import splice.app.desktop.catalog.PublishedCatalog
import splice.app.desktop.catalog.SelectorAliases
import splice.app.desktop.catalog.ServedModel
import splice.app.provider.ProviderLogin
import splice.app.provider.ServedProvider
import splice.client.models.AnthropicTiers
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

internal class DesktopModelSettingsTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `non-Claude reasoning models get Desktop effort control even when no Claude Opus is served`() {
        val modelId = "Inkling-2-Small"
        val vocabulary = ChatEffortVocabularyConfig(
            default = "max",
            levels = mapOf("low" to "low", "medium" to "medium", "high" to "high", "xhigh" to "xhigh", "max" to "max"),
        )
        val realinfer = stubProvider(
            key = "realinfer",
            row = ModelEntry(modelId, "Inkling 2 Small", contextWindow = 409_600),
            vocabulary = vocabulary,
        )
        val local = stubProvider(
            key = "local",
            row = ModelEntry("thinker", "Thinker", contextWindow = 128_000),
            reasoningEffort = true,
        )
        val lineup = catalogued(
            DesktopLineup(
                providers = listOf(realinfer, local),
                models = listOf(doorModel("realinfer", modelId), doorModel("local", "thinker")),
                leftOut = emptyList(),
                aliases = SelectorAliases(listOf("realinfer", "local")),
            ),
        )

        val settings = DoorCatalog(lineup).inferenceModels(null).map { it.jsonObject }
        val realinferRow = settings.single { it.getValue("name").jsonPrimitive.content.endsWith(modelId) }
        assertEquals("claude-opus-4-8", realinferRow.getValue("behavesAs").jsonPrimitive.content)
        assertEquals("max", realinferRow.getValue("maxEffort").jsonPrimitive.content)

        val localRow = settings.single { it.getValue("name").jsonPrimitive.content.endsWith("thinker") }
        assertEquals("claude-opus-4-8", localRow.getValue("behavesAs").jsonPrimitive.content)
        assertEquals("high", localRow.getValue("maxEffort").jsonPrimitive.content)
    }

    @Test
    fun `reasoning levels outside Desktop's low-to-max ladder do not emit behavesAs`() {
        val provider = stubProvider("work", ModelEntry("minimal-only", "Minimal Only", contextWindow = 200_000))
        val fact = CatalogModel(
            provider = "work",
            id = "minimal-only",
            label = "Minimal Only",
            reasoningLevels = listOf("none", "minimal"),
            reasons = true,
        )
        val served = ServedModel(fact, provider, listOf(doorModel("work", "minimal-only")), claude = null)
        val settings = DesktopModelSettings(AnthropicTiers(), emptyMap()).models(listOf(served)).single().jsonObject
        assertNull(settings["behavesAs"])
        assertNull(settings["maxEffort"])
    }

    private fun catalogued(lineup: DesktopLineup): DesktopLineup {
        val published = PublishedCatalog(CatalogBuild(), CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined)
        runBlocking { published.publish(lineup) }
        return lineup.copy(catalog = published.current)
    }

    private fun stubProvider(
        key: String,
        row: ModelEntry,
        vocabulary: ChatEffortVocabularyConfig? = null,
        reasoningEffort: Boolean? = null,
    ): ServedProvider = EffortStubProvider(
        key = key,
        catalog = ModelCatalog(discoveryPrefix = "$key--", models = listOf(row), defaultContextWindow = 200_000),
        effortVocabulary = vocabulary,
        reasoningEffort = reasoningEffort,
    )

    private fun doorModel(provider: String, id: String): DoorModel =
        DoorModel("$provider--$id", id, provider, id, discovered = false)
}

private class EffortStubProvider(
    override val key: String,
    override val catalog: ModelCatalog,
    override val effortVocabulary: ChatEffortVocabularyConfig? = null,
    override val reasoningEffort: Boolean? = null,
) : ServedProvider {
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String = catalog.models.first().id
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val usesLogin: Boolean = false
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 0
    override val requestReadTimeoutMs: Long = 0

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("not used")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("not used")
}
