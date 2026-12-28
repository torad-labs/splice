// OpenRouter ships a real model surface. Loading the topology is not enough:
// catalogFor is where modelsFor runs, and that is where duplicate-id and unknown-slot refuse boot. Nov 30, 2026 (0.7.0):
// the add writes the provider alone, so the catalog is the gateway's own selection for it (GatewayProviderRoute).
package splice.onboarding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.DiscoveredModel
import splice.core.model.ModelRates
import splice.core.topology.gateway.GatewayProviderRoute
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class OpenRouterProfileTest {
    private val profile = requireNotNull(AddProfiles().find("openrouter")) { "openrouter profile missing" }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the emitted topology actually loads`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        Files.writeString(path, DAEMON_BLOCK + AddProfiles().toml(profile, "openrouter"))
        val topology = TopologyLoader.loadOrMaterialize(path)
        assertTrue(topology.heads.isEmpty(), "splice add writes no head")
        val provider = requireNotNull(topology.providers["openrouter"]) { "openrouter provider absent" }
        assertTrue(provider.models.isEmpty(), "cloud profiles discover models from the API instead of hardcoding rows")
        val catalog = provider.catalogFor(GatewayProviderRoute("openrouter", provider).selection)
        assertTrue(catalog.models.isEmpty(), "no hardcoded models before live discovery runs")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `adding OpenRouter writes no hardcoded models and discovers models live from its API`() {
        val topology = TopologyLoader.parse(DAEMON_BLOCK + AddProfiles().toml(profile, "openrouter"))
        val provider = topology.providers.getValue("openrouter")
        val served = GatewayProviderRoute("openrouter", provider).selection
        val listed = DiscoveredModel(
            id = "fixture/extra-model",
            contextWindow = 64_000,
            rates = ModelRates(input = 0.5, cacheRead = 0.1, output = 2.0),
        )
        val catalog = provider.catalogFor(served, discovered = listOf(listed))
        assertEquals(listOf(listed.id), catalog.models.map { it.id })
        assertEquals(listed.rates, catalog.models.single { it.id == listed.id }.rates)
        assertEquals(64_000L, catalog.contextWindowFor(listed.id))
        assertTrue(provider.tierModels.isEmpty(), "no hardcoded model_slots on cloud profiles")
        assertTrue(topology.heads.isEmpty(), "the provider stands alone with no head beside it")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `openrouter profile excludes batch and free noise without hardcoding models`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        Files.writeString(path, DAEMON_BLOCK + AddProfiles().toml(profile, "openrouter"))
        val provider = TopologyLoader.loadOrMaterialize(path).providers.getValue("openrouter")
        assertTrue(provider.models.isEmpty())
        assertEquals(listOf("*:batch", "*:free"), provider.discovery.exclude)
    }
}

private val DAEMON_BLOCK = """
    [daemon]
    control_port = 3096
""".trimIndent() + "\n"
