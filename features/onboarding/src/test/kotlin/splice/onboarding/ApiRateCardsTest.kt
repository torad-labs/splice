// What a turn costs on a provider `splice add` writes: the profile names no rate, so the price is the shipped table's
// (published-rates.tsv). A long-context tier written by hand with a part missing takes its provider off.
package splice.onboarding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.ModelCatalog
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.topology.gateway.GatewayProviderRoute
import splice.topology.TopologyLoader

/** A turn of a million input tokens, none cached, and a million output tokens. */
private val MILLION_EACH_WAY = mapOf(
    PerfKeys.IN_TOKENS to 1_000_000L,
    PerfKeys.CACHED_TOKENS to 0L,
    PerfKeys.CACHE_WRITE_TOKENS to 0L,
    PerfKeys.OUT_TOKENS to 1_000_000L,
)

class ApiRateCardsTest {
    /** The provider's catalog as the gateway serves it, from the profile's emitted TOML. */
    private fun catalogOf(profileName: String, key: String): ModelCatalog {
        val profile = requireNotNull(AddProfiles().find(profileName)) { "$profileName profile missing" }
        val emitted = AddProfiles().toml(profile, key)
        val provider = TopologyLoader.parse("[daemon]\ncontrol_port = 3096\n$emitted").providers.getValue(key)
        return provider.catalogFor(GatewayProviderRoute(key, provider).selection)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `discovered codex models price from published rates without hardcoded profile rows`() {
        val catalog = catalogOf("codex", "codex")
        assertTrue(catalog.models.isEmpty(), "codex profile hardcodes no model rows")
        val price = TurnPrice(catalog)
        val usd = requireNotNull(price.usd("gpt-6-sol", MILLION_EACH_WAY)) { "gpt-6-sol has no published price" }
        assertTrue(usd > 0.0, "expected positive USD from published rate card, got $usd")
    }

    // The team tally (TeamsEconomics.kt PerfTally.rates) and TurnPrice resolve a turn's card the same way:
    // the stripped model id against the head's catalog, then the shipped table. The head names no model, so
    // the turns Claude Code sends are priced from the table: Fable 5.2, which had no row until Nov 11, 2026
    // and counted every turn on it as unpriced, and the dated Haiku 4.5 id its background turns still carry.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the turns Claude Code sends on the claude profile are priced`() {
        val catalog = catalogOf("claude", "claude-splice")
        assertTrue(catalog.models.isEmpty(), "the claude profile names no model, so no card of its own prices one")
        val price = TurnPrice(catalog)
        assertEquals(48.0, price.usd("claude-fable-5-2", MILLION_EACH_WAY))
        assertEquals(6.0, price.usd("claude-haiku-4-5-20251001", MILLION_EACH_WAY))
    }

    @Test
    fun `a half-declared tier takes its provider off, naming what is missing`() {
        val halfTier = """
            [daemon]
            control_port = 3096

            [providers.x]
            dialect = "openai-responses"
            base_url = "https://api.example.test/v1"
            auth = { kind = "api-key", env = "X_API_KEY" }
            [[providers.x.models]]
            id = "m"
            label = "M"
            context_window = 500000
            rates = { input = 2.0, cache_read = 0.5, output = 6.0, long_context_input = 4.0 }
        """.trimIndent()
        val off = TopologyLoader.parse(halfTier).off.single()
        assertEquals("providers.x", off.part)
        assertTrue("long_context_over_input_tokens" in off.reason, off.text())
    }
}
