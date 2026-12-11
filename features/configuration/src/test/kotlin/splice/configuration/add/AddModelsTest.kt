// OpenRouter discovers its models live from its API rather than hardcoding static rows in AddProfileCatalog.
// AddModelOffers therefore offers no hardcoded cloud rows; AddModelCompose still appends explicit rows fail-closed.
package splice.configuration.add

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.ModelRates
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class AddModelsTest {

    @Test
    fun `openrouter profile offers no hardcoded rows because models are discovered live`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        val profile = requireNotNull(AddProfiles().find("openrouter"))
        Files.writeString(path, AddProfiles().toml(profile, "openrouter"))
        val topology = TopologyLoader.parse(Files.readString(path))
        assertTrue(topology.providers.getValue("openrouter").models.isEmpty())
        assertTrue(AddModelOffers().of(topology).single().remaining.isEmpty())
    }

    @Test
    fun `a file with no OpenRouter provider offers nothing`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        val deepseek = requireNotNull(AddProfiles().find("deepseek"))
        Files.writeString(path, AddProfiles().toml(deepseek, "deepseek"))
        assertTrue(AddModelOffers().of(TopologyLoader.parse(Files.readString(path))).isEmpty())
    }

    @Test
    fun `compose appends an explicit custom model row cleanly and preserves existing bytes`(@TempDir dir: Path) {
        val path = dir.resolve("splice.toml")
        val profile = requireNotNull(AddProfiles().find("openrouter"))
        val existing = AddProfiles().toml(profile, "openrouter")
        Files.writeString(path, existing)
        val model = AddModel(
            "vendor/custom-model",
            "Custom Model",
            256_000L,
            rates = ModelRates(input = 1.0, cacheRead = 0.1, output = 4.0),
        )
        val plan = AddModelPlan(AddModelOffer("openrouter", listOf(model)), listOf(model))
        val composed = AddModelCompose()(existing, plan) as AddModelComposed.Edited
        assertTrue(composed.text.startsWith(existing.trimEnd('\n')))
        val parsed = TopologyLoader.parse(composed.text).providers.getValue("openrouter").models.single()
        assertEquals("vendor/custom-model", parsed.id)
        assertEquals(256_000L, parsed.contextWindow)
        assertEquals(model.rates, parsed.rates)
    }

    @Test
    fun `console profile views ask for manual models only on local and custom endpoints`() {
        val views = AddViews()
        val profiles = AddProfiles().catalog()
        val byName = profiles.associate { profile ->
            val asks = views.profile(profile).getValue("asks").jsonArray.map { it.jsonPrimitive.content }
            profile.name to asks
        }
        val cloud = listOf("codex", "grok", "kimi", "muse", "deepseek", "openrouter", "claude")
        cloud.forEach { name ->
            assertEquals(emptyList<String>(), byName.getValue(name), "cloud profile '$name' must not ask for models")
        }
        assertTrue("models" in byName.getValue("local"), "local profile must still accept manual models")
        assertTrue("models" in byName.getValue("api-key"), "custom api-key profile must still accept manual models")
    }

    @Test
    fun `a composition the loader rejects is refused with its reason`() {
        val profile = requireNotNull(AddProfiles().find("openrouter"))
        val existing = AddProfiles().toml(profile, "openrouter")
        val bad = AddModel("vendor/broken\"quote", "Broken", 128_000L)
        val plan = AddModelPlan(AddModelOffer("openrouter", listOf(bad)), listOf(bad))
        val composed = AddModelCompose()(existing, plan)
        assertTrue(composed is AddModelComposed.Refused, "expected refusal, got $composed")
        val sentence = (composed as AddModelComposed.Refused).sentence
        assertTrue(sentence.startsWith("the models do not parse with splice.toml"), sentence)
    }
}
