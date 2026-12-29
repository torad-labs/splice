// Shared door context window resolution: `GET /door/launch` and `splice share status` read the starting model's real
// context window from the published catalog rather than a stale persisted window, with clean fallbacks before the
// catalog has published or when no account is signed in yet.
package splice.desktop

import io.ktor.server.application.ApplicationCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaFull
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.SelectorAliases
import splice.head.GatewayTurn
import splice.models.catalog.CatalogModel
import splice.models.catalog.ProviderCatalog
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

internal class NetworkDoorWindowTest {
    private val windows = NetworkDoorWindow()

    @Test
    fun `reads the starting model context window from the published catalog over a stale fallback`() {
        val catalog = ProviderCatalog(
            listOf(CatalogModel("realinfer", "Inkwell-2-Small", "Inkwell 2 Small", contextWindow = 442_368)),
        )
        assertEquals(442_368L, inkwellWindow(serving = 409_600, catalog))
    }

    @Test
    fun `falls back to the provider serving window when the catalog has not published yet`() {
        assertEquals(442_368L, inkwellWindow(serving = 442_368, ProviderCatalog()))
    }

    /** The window read for a provider's one model, which it serves at [serving], with [catalog] published. */
    private fun inkwellWindow(serving: Long, catalog: ProviderCatalog): Long? {
        val selector = "claude-realinfer--Inkwell-2-Small"
        val provider = provider("realinfer", listOf(ModelEntry("Inkwell-2-Small", contextWindow = serving)))
        val model = DoorModel(selector, "Inkwell 2 Small", "realinfer", "Inkwell-2-Small")
        return windows.of(lineupOf(provider to listOf(model)).copy(catalog = catalog), selector)
    }

    @Test
    fun `returns null so the caller falls back to the lane default when no starting model is served yet`() {
        val lineup = DesktopLineup(
            providers = emptyList(),
            models = emptyList(),
            leftOut = emptyList(),
            aliases = SelectorAliases(emptyList()),
            catalog = ProviderCatalog(),
        )

        assertNull(windows.of(lineup, null))
    }

    @Test
    fun `uses the 1m variant serving window when the starting model carries a 1m suffix`() {
        val rows = listOf(
            ModelEntry("grok-4.3", contextWindow = 256_000),
            ModelEntry("grok-4.3[1m]", contextWindow = 1_000_000),
        )
        val provider = provider("xai", rows)
        val catalog = ProviderCatalog(
            listOf(CatalogModel("xai", "grok-4.3", "Grok 4.3", contextWindow = 256_000)),
        )
        val lineup = DesktopLineup(
            providers = listOf(provider),
            models = listOf(
                DoorModel("claude-xai--4.3", "Grok 4.3", "xai", "grok-4.3"),
                DoorModel("claude-xai--4.3[1m]", "Grok 4.3 (1M)", "xai", "grok-4.3[1m]"),
            ),
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf("xai")),
            catalog = catalog,
        )

        val resolved = windows.of(lineup, "claude-xai--4.3[1m]")
        assertEquals(1_000_000L, resolved)
    }

    private fun provider(key: String, rows: List<ModelEntry>): DoorProvider = object : DoorProvider {
        override val key: String = key
        override val catalog: ModelCatalog = ModelCatalog(
            discoveryPrefix = "claude-$key--",
            pinnedModel = rows.first().id,
            defaultContextWindow = rows.first().contextWindow,
            models = rows,
        )
        override val usesLogin: Boolean = false
        override val forwardsClientAuth: Boolean = false
        override val maxRequestBytes: Int = 1024 * 1024
        override val requestReadTimeoutMs: Long = 30_000L
        override val tiers: Map<String, String> = emptyMap()
        override val pinnedModel: String = rows.first().id
        override val dialect: String? = null
        override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
        override fun quotaFull(): QuotaFull? = null
        override suspend fun login(): ProviderLogin = ProviderLogin.Ready
        override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("unused")
        override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("unused")
    }
}
