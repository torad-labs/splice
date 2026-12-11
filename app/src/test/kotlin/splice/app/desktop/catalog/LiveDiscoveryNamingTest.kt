package splice.app.desktop.catalog

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.DoorAsk
import splice.app.desktop.DoorRouting
import splice.app.provider.ProviderLogin
import splice.app.provider.ServedProvider
import splice.core.model.CatalogWindows
import splice.core.model.ClientModelNames
import splice.core.model.LiveWindows
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

internal class LiveDiscoveryNamingTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `models discovered after daemon boot still get neutralized readable ids for Desktop`() {
        val bootRow = ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)
        val newRow = ModelEntry("gpt-6.3-astra", "GPT-6.3 Astra", contextWindow = 272_000, discovered = true)
        var liveModels = listOf(bootRow)
        val liveCatalog = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(bootRow),
            defaultContextWindow = 272_000,
            windows = CatalogWindows(
                liveWindows = LiveWindows {
                    ModelCatalog("claude-codex--", liveModels, defaultContextWindow = 272_000)
                },
            ),
        )
        // Touch boot-time names before gpt-6.3-astra exists (reproducing long-running daemon boot).
        assertEquals("claude-oai--6.2-sol", liveCatalog.names.nameOf("gpt-6.2-sol"))

        // Later refresh discovers gpt-6.3-astra.
        liveModels = listOf(bootRow, newRow)
        val provider = LiveNamingProvider("codex", liveCatalog)
        val rawLineup = DesktopLineup(
            providers = listOf(provider),
            models = listOf(
                DoorModel("claude-codex--gpt-6.2-sol", "GPT-6.2 Sol", "codex", "gpt-6.2-sol", discovered = true),
                DoorModel("claude-codex--gpt-6.3-astra", "GPT-6.3 Astra", "codex", "gpt-6.3-astra", discovered = true),
            ),
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf("codex")),
        )
        val published = PublishedCatalog(CatalogBuild(), CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined)
        runBlocking { published.publish(rawLineup) }
        val lineup = rawLineup.copy(catalog = published.current)
        val catalog = DoorCatalog(lineup)
        val desktopIds = catalog.discovery(surface = ModelDiscovery.DESKTOP).getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val settingsIds = catalog.inferenceModels(null)
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }

        assertTrue("claude-oai--6.3-astra" in desktopIds, "expected neutralized id in discovery: $desktopIds")
        assertTrue("claude-oai--6.3-astra" in settingsIds, "expected neutralized id in inferenceModels: $settingsIds")
        assertTrue(desktopIds.all(ClientModelNames::kept), "Desktop drops un-neutralized ids: $desktopIds")
        val ask = DoorAsk(
            buildJsonObject { put("model", "claude-oai--6.3-astra") },
            "claude-oai--6.3-astra",
            session = "s1",
        )
        assertEquals("gpt-6.3-astra", DoorRouting().of(lineup, ask, null, named = true)?.upstream)
    }
}

private class LiveNamingProvider(
    override val key: String,
    override val catalog: ModelCatalog,
) : ServedProvider {
    override val usesLogin: Boolean = true
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = null
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 0
    override val requestReadTimeoutMs: Long = 0

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("naming test serves no turn")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("naming test counts no turn")
}
