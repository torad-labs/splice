// A pooled provider's catalog is the ids its servers publish ([server.upstreams]); a declared row decorates every
// published id that spells it. Its client_model presents one Claude model as one row, so when two published ids spell
// the same declared row only one of them may carry it, or PresentedRows refuses the catalog and the provider cannot
// be served. check-config cannot see this: it depends on what the servers publish.
package splice.core.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.model.DiscoveredModel
import splice.core.model.ModelEntry
import splice.core.topology.gateway.GatewayProviderRoute

class PooledClientModelTest {
    private val provider = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "http://box:8000/v1",
        auth = AuthConfig("api-key", env = "BOX_KEY"),
        models = listOf(ModelEntry("bonsai-2-27b", contextWindow = 131_072, clientModel = "claude-sonnet-4-6")),
    )
    private val route = GatewayProviderRoute("box", provider, publishedOnly = true)

    private fun catalog(vararg published: DiscoveredModel) = published.toList().let { live ->
        provider.catalogFor(route.selection, discovered = live, liveDiscovered = live, publishedOnly = true)
    }

    @Test
    fun `two published ids spelling one declared row present its Claude model once, on the exact id`() {
        val pooled = catalog(
            DiscoveredModel("bonsai-2-27b-q4", aliases = listOf("bonsai-2-27b")),
            DiscoveredModel("bonsai-2-27b"),
        )
        assertEquals(listOf("bonsai-2-27b-q4", "bonsai-2-27b"), pooled.availableModelIds())
        assertEquals(mapOf("claude-sonnet-4-6" to "bonsai-2-27b"), pooled.presented.overrides)
        assertEquals(131_072, pooled.contextWindowFor("bonsai-2-27b-q4"))
    }

    @Test
    fun `with no published id equal to the declared one, the first that spells it presents it`() {
        val pooled = catalog(
            DiscoveredModel("bonsai-a", aliases = listOf("bonsai-2-27b")),
            DiscoveredModel("bonsai-b", aliases = listOf("bonsai-2-27b")),
        )
        assertEquals(mapOf("claude-sonnet-4-6" to "bonsai-a"), pooled.presented.overrides)
        assertEquals(131_072, pooled.contextWindowFor("bonsai-b"))
    }

    @Test
    fun `a published id that renders another declared row does not take this row's Claude model`() {
        val haiku = ModelEntry("bonsai-2-9b", contextWindow = 65_536, clientModel = "claude-haiku-4-5")
        val two = provider.copy(models = provider.models + haiku)
        val live = listOf(
            DiscoveredModel("bonsai-x", aliases = listOf("bonsai-2-27b", "bonsai-2-9b")),
            DiscoveredModel("bonsai-y", aliases = listOf("bonsai-2-9b")),
        )
        val pooled = two.catalogFor(
            GatewayProviderRoute("box", two, publishedOnly = true).selection,
            discovered = live,
            liveDiscovered = live,
            publishedOnly = true,
        )
        assertEquals(
            mapOf("claude-sonnet-4-6" to "bonsai-x", "claude-haiku-4-5" to "bonsai-y"),
            pooled.presented.overrides,
        )
    }

    @Test
    fun `a pin naming a declared row resolves to the same published id that presents it`() {
        val pinned = provider.copy(pinnedModel = "bonsai-2-27b", modelSlots = mapOf("sonnet" to "bonsai-2-27b"))
        val selection = GatewayProviderRoute("box", pinned, publishedOnly = true).selection
        val live = listOf(
            DiscoveredModel("bonsai-2-27b-q4", aliases = listOf("bonsai-2-27b")),
            DiscoveredModel("bonsai-2-27b"),
        )
        val pooled = pinned.catalogFor(selection, discovered = live, liveDiscovered = live, publishedOnly = true)
        assertEquals("bonsai-2-27b", pooled.pinnedModel)
        assertEquals(mapOf("claude-sonnet-4-6" to "bonsai-2-27b"), pooled.presented.overrides)
    }
}
