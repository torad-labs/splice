// The model catalog built from signed-in, configured providers: what each provider's own list publishes, once per
// (provider, id), credential-free, and rewritten rather than merged across a restart (CatalogFile, StatePaths
// .modelCatalogFile).
package splice.app.desktop

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.catalog.CatalogFile
import splice.app.desktop.catalog.DoorCatalogMetadata
import splice.core.model.DiscoveredModel
import splice.core.model.LiveWindows
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.util.LogSink
import splice.models.catalog.CatalogBuild
import splice.models.catalog.CatalogSource
import java.nio.file.Path

internal class CatalogBuildTest {
    private val build = CatalogBuild(DoorCatalogMetadata)

    @Test
    fun `a model its provider lists carries that list's name, description and reasoning levels`() {
        val listed = DiscoveredModel(
            id = "gpt-6.2-sol",
            label = "GPT-6.2 Sol",
            runtimeMetadata = ModelRuntimeMetadata(
                listing = ModelListing(
                    description = "the chat backend's flagship",
                    efforts = listOf("low", "medium", "high"),
                    defaultEffort = "medium",
                    reasons = true,
                ),
            ),
        )
        val entry = ModelEntry(id = "gpt-6.2-sol", label = "sol", contextWindow = 272_000, listed = listed)
        val catalog = catalogOf(entry)

        val built = build.of(listOf(CatalogSource("codex", catalog)))

        assertEquals(1, built.models.size)
        val model = built.models.single()
        assertEquals("codex", model.provider)
        assertEquals("gpt-6.2-sol", model.id)
        assertEquals("GPT-6.2 Sol", model.label)
        assertEquals("the chat backend's flagship", model.description)
        assertEquals(listOf("low", "medium", "high"), model.reasoningLevels)
        assertEquals("medium", model.defaultReasoningLevel)
        assertTrue(model.reasons)
    }

    // Dec 9, 2026: until then this row had no levels and so no effort control in Claude Desktop, while each turn it
    // ran was already sent an effort. Mutant: give the default only for `reasoning_effort = true` or a list that says
    // the model reasons, and a model splice.toml alone declares has no levels.
    @Test
    fun `a model no list names carries splice toml's label and low, medium and high as its reasoning levels`() {
        val entry = ModelEntry(id = "acme-coder", label = "Acme Coder", contextWindow = 128_000)
        val catalog = catalogOf(entry)

        val built = build.of(listOf(CatalogSource("work", catalog)))

        val model = built.models.single()
        assertEquals("Acme Coder", model.label)
        assertEquals("", model.description)
        assertEquals(listOf("low", "medium", "high"), model.reasoningLevels)
        assertEquals("high", model.defaultReasoningLevel)
        assertEquals(true, model.reasons)
    }

    // Mutant: believe a list that says a model takes no reasoning, and that model loses its effort control.
    @Test
    fun `a list that says a model does not reason leaves its levels, and reasoning_effort false takes them`() {
        val row = buildJsonObject {
            put("supports_reasoning", false)
            putJsonObject("capabilities") { putJsonObject("effort") { put("supported", false) } }
        }
        val entry = ModelEntry(
            id = "acme-fast",
            contextWindow = 128_000,
            listed = DiscoveredModel(
                id = "acme-fast",
                runtimeMetadata = ModelRuntimeMetadata(listing = ModelListing(source = row)),
            ),
        )

        val served = build.of(listOf(CatalogSource("work", catalogOf(entry)))).models.single()
        assertEquals(listOf("low", "medium", "high"), served.reasoningLevels)
        assertEquals("high", served.defaultReasoningLevel)

        val off = build.of(
            listOf(CatalogSource("work", catalogOf(entry), reasoningEffort = false)),
        ).models.single()
        assertEquals(emptyList<String>(), off.reasoningLevels)
    }

    @Test
    fun `one of Claude's own models keeps the levels its list names and is given no others`() {
        val entry = ModelEntry(id = "claude-opus-5-5", contextWindow = 200_000)

        val model = build.of(listOf(CatalogSource("claude", catalogOf(entry)))).models.single()

        assertEquals(emptyList<String>(), model.reasoningLevels)
    }

    @Test
    fun `a provider's declared effort vocabulary names the levels of a model its endpoint says nothing about`() {
        val entry = ModelEntry(id = "GLM-5.3-Flash", label = "GLM-5.3-Flash (real-infer)", contextWindow = 491_520)
        val other = ModelEntry(id = "GLM-other", contextWindow = 491_520)
        val vocabulary = ChatEffortVocabularyConfig(
            default = "high",
            levels = mapOf(
                "none" to "low",
                "minimal" to "low",
                "light" to "low",
                "low" to "low",
                "medium" to "high",
                "high" to "high",
                "xhigh" to "max",
                "max" to "max",
                "ultra" to "max",
            ),
            modelPattern = "^GLM-5[.]3-Flash",
        )

        val built = build.of(
            listOf(CatalogSource("realinfer", catalogOf(entry, other), vocabulary)),
        )

        val glm = built.models.single { it.id == "GLM-5.3-Flash" }
        assertEquals(listOf("low", "high", "max"), glm.reasoningLevels)
        assertEquals("high", glm.defaultReasoningLevel)
        assertTrue(glm.reasons)
        // A model the vocabulary's pattern misses is sent the three budget tiers, so those are its levels.
        assertEquals(
            listOf("low", "medium", "high"),
            built.models.single { it.id == "GLM-other" }.reasoningLevels,
        )
    }

    @Test
    fun `the endpoint's own effort list wins over a provider's declared vocabulary`() {
        val listed = DiscoveredModel(
            id = "GLM-5.3-Flash",
            runtimeMetadata = ModelRuntimeMetadata(
                listing = ModelListing(
                    efforts = listOf("low", "medium", "high"),
                    defaultEffort = "medium",
                    reasons = true,
                ),
            ),
        )
        val entry = ModelEntry(id = "GLM-5.3-Flash", contextWindow = 491_520, listed = listed)
        val vocabulary = ChatEffortVocabularyConfig(
            default = "high",
            levels = mapOf("low" to "low", "high" to "high", "max" to "max"),
        )

        val built = build.of(listOf(CatalogSource("realinfer", catalogOf(entry), vocabulary)))

        val model = built.models.single()
        assertEquals(listOf("low", "medium", "high"), model.reasoningLevels)
        assertEquals("medium", model.defaultReasoningLevel)
    }

    @Test
    fun `explicit reasoning_effort true or endpoint reasons flag publishes default effort levels`() {
        val local = ModelEntry(id = "local-thinker", contextWindow = 128_000)
        val localBuilt = build.of(
            listOf(CatalogSource("local", catalogOf(local), reasoningEffort = true)),
        ).models.single()
        assertEquals(listOf("low", "medium", "high"), localBuilt.reasoningLevels)
        assertEquals("high", localBuilt.defaultReasoningLevel)
        assertTrue(localBuilt.reasons)

        val openrouter = ModelEntry(
            id = "deepseek/deepseek-r1",
            contextWindow = 128_000,
            listed = DiscoveredModel(
                id = "deepseek/deepseek-r1",
                runtimeMetadata = ModelRuntimeMetadata(listing = ModelListing(reasons = true)),
            ),
        )
        val routerBuilt = build.of(listOf(CatalogSource("openrouter", catalogOf(openrouter)))).models.single()
        assertEquals(listOf("low", "medium", "high"), routerBuilt.reasoningLevels)
        assertEquals("high", routerBuilt.defaultReasoningLevel)
        assertTrue(routerBuilt.reasons)
    }

    @Test
    fun `explicit reasoning_effort false suppresses declared vocabulary and default reasoning levels`() {
        val entry = ModelEntry(id = "muse-ember-1.1", contextWindow = 1_000_000)
        val catalog = catalogOf(entry).copy(vendorBaseUrl = "https://api.meta.ai/v1")
        val vocabulary = ChatEffortVocabularyConfig(
            default = "max",
            levels = mapOf("low" to "low", "max" to "max"),
        )
        val disabled = build.of(
            listOf(CatalogSource("muse", catalog, effortVocabulary = vocabulary, reasoningEffort = false)),
        ).models.single()
        assertEquals(emptyList<String>(), disabled.reasoningLevels)
        assertEquals(null, disabled.defaultReasoningLevel)
        assertEquals(false, disabled.reasons)

        val withVocab = build.of(
            listOf(CatalogSource("muse", catalog, effortVocabulary = vocabulary)),
        ).models.single()
        assertEquals(listOf("low", "max"), withVocab.reasoningLevels)
        assertEquals("max", withVocab.defaultReasoningLevel)

        val fallback = build.of(listOf(CatalogSource("muse", catalog))).models.single()
        assertEquals(listOf("low", "medium", "high"), fallback.reasoningLevels)
        assertEquals("high", fallback.defaultReasoningLevel)
    }

    @Test
    fun `a curated name replaces an id-shaped provider label but not a meaningful provider name`() {
        val raw = ModelEntry(
            id = "k3-256k",
            label = "Kimi K3 (256k)",
            contextWindow = 256_000,
            listed = DiscoveredModel(id = "k3-256k", label = "K3-256k"),
        )
        val current = ModelEntry(
            id = "kimi-for-coding",
            label = "Kimi K2.7 Code",
            contextWindow = 256_000,
            listed = DiscoveredModel(id = "kimi-for-coding", label = "K2.8 Preview"),
        )

        val models = build.of(listOf(CatalogSource("kimi", catalogOf(raw, current)))).models

        assertEquals(listOf("Kimi K3 (256k)", "K2.8 Preview"), models.map { it.label })
    }

    @Test
    fun `a model with no published or configured label gets one readable name in the catalog`() {
        val entry = ModelEntry(id = "grok-4.20-multi-agent", contextWindow = 256_000)
        val model = build.of(listOf(CatalogSource("xai", catalogOf(entry)))).models.single()

        assertEquals("Grok 4.20 Multi Agent", model.label)
    }

    @Test
    fun `custom model file names become readable while a configured name is preserved`() {
        val id = "/models/Inkwell-2-Small-e4853745-Q3_K_M-imatrix.gguf"
        val raw = ModelEntry(id = id, label = id.substringAfterLast('/'), contextWindow = 256_000)
        val named = raw.copy(label = "Inkwell 2 Small (local)")

        assertEquals(
            "Inkwell 2 Small",
            build.of(listOf(CatalogSource("local", catalogOf(raw)))).models.single().label,
        )
        assertEquals(
            "Inkwell 2 Small (local)",
            build.of(listOf(CatalogSource("local", catalogOf(named)))).models.single().label,
        )
    }

    @Test
    fun `listed models derive readable names and default reasoning without hardcoded metadata tables`() {
        val ids = listOf("muse-spark-1.3", "muse-ember-1.0", "assetgen-pro-1.0")
        val catalog = catalogOf(*ids.map { ModelEntry(it, contextWindow = 1_000_000) }.toTypedArray())
            .copy(vendorBaseUrl = "https://api.meta.ai/v1")

        val models = build.of(listOf(CatalogSource("muse", catalog))).models

        assertEquals(ids, models.map { it.id })
        assertTrue(models.all { it.label.isNotBlank() })
        assertEquals("Muse Spark 1.3", models.first { it.id == "muse-spark-1.3" }.label)
        assertEquals(listOf("low", "medium", "high"), models.first { it.id == "muse-spark-1.3" }.reasoningLevels)
        assertEquals("high", models.first { it.id == "muse-spark-1.3" }.defaultReasoningLevel)
    }

    @Test
    fun `provider and configured details are read from each listing`() {
        val id = "muse-ember-1.0"
        val entry = ModelEntry(
            id,
            label = "My Ember",
            description = "Configured description",
            contextWindow = 1_000_000,
            listed = DiscoveredModel(
                id = id,
                label = "Provider Ember",
                runtimeMetadata = ModelRuntimeMetadata(listing = ModelListing(description = "Provider description")),
            ),
        )
        val catalog = catalogOf(entry).copy(vendorBaseUrl = "https://api.meta.ai/v1")
        val published = build.of(listOf(CatalogSource("muse", catalog))).models.single()
        assertEquals("Provider Ember", published.label)
        assertEquals("Provider description", published.description)

        val configuredCatalog = catalog.copy(models = listOf(entry.copy(listed = null)))
        val configured = build.of(listOf(CatalogSource("muse", configuredCatalog))).models.single()
        assertEquals("My Ember", configured.label)
        assertEquals("Configured description", configured.description)

        val other = catalogOf(ModelEntry(id, contextWindow = 1_000_000))
            .copy(vendorBaseUrl = "https://other.example/v1")
        assertEquals("", build.of(listOf(CatalogSource("other", other))).models.single().description)
    }

    @Test
    fun `no cloud host or model spelling injects a description into a bare listing`() {
        val examples = listOf(
            AnthropicModelMetadata.ANTHROPIC_HOST to AnthropicModelMetadata.descriptions,
            GrokModelMetadata.GROK_HOST to GrokModelMetadata.models.mapValues { it.value.listing.description },
            KimiModelMetadata.KIMI_HOST to KimiModelMetadata.descriptions,
            MuseModelMetadata.MUSE_HOST to MuseModelMetadata.models.mapValues { it.value.listing.description },
            DeepSeekModelMetadata.DEEPSEEK_HOST to DeepSeekModelMetadata.descriptions,
        )
        for ((host, descriptions) in examples) {
            val listed = descriptions.map { (id, text) ->
                val facts = ModelRuntimeMetadata(listing = ModelListing(description = text))
                ModelEntry(id, contextWindow = 128_000, listed = DiscoveredModel(id, id, runtimeMetadata = facts))
            }
            val catalog = catalogOf(*listed.toTypedArray()).copy(vendorBaseUrl = "https://$host/v1")
            val initial = build.of(listOf(CatalogSource("work", catalog)))
            assertEquals(descriptions, initial.models.associate { it.id to it.description })
            val bare = listed.flatMap { listOf(it.copy(listed = null), it.copy(id = it.id.uppercase(), listed = null)) }
            val refreshed = catalog.copy(models = bare)
            val sources = listOf(
                CatalogSource("work", refreshed),
                CatalogSource("other", refreshed.copy(vendorBaseUrl = "https://$host.example/v1")),
            )
            assertTrue(build.of(sources).models.all { it.description.isEmpty() }, host)
        }
    }

    @Test
    fun `one model two providers serve is listed once per provider, never collapsed across them`() {
        val a = catalogOf(ModelEntry(id = "claude-opus-5-5", contextWindow = 200_000))
        val b = catalogOf(ModelEntry(id = "claude-opus-5-5", contextWindow = 200_000))

        val built = build.of(listOf(CatalogSource("claudex", a), CatalogSource("claude-grok", b)))

        assertEquals(setOf("claudex", "claude-grok"), built.models.map { it.provider }.toSet())
        assertEquals(2, built.models.size)
    }

    @Test
    fun `a provider's own 1M-tagged row over the same model is listed once, on the first`() {
        val catalog = catalogOf(
            ModelEntry(id = "k3", contextWindow = 256_000),
            ModelEntry(id = "k3[1m]", contextWindow = 1_000_000),
        )

        val built = build.of(listOf(CatalogSource("kimi", catalog)))

        assertEquals(1, built.models.size)
        assertEquals("k3", built.models.single().id)
    }

    @Test
    fun `each publication reads the live roster rather than boot models or the previous publication`() {
        val boot = catalogOf(ModelEntry("before", contextWindow = 32_000))
        var roster = catalogOf(ModelEntry("first", contextWindow = 96_000))
        val live = boot.copy(windows = boot.windows.copy(liveWindows = LiveWindows { roster }))
        val source = CatalogSource("work", live)
        val first = build.of(listOf(source))
        roster = catalogOf(ModelEntry("next", contextWindow = 128_000))
        val second = build.of(listOf(source))
        assertEquals("first", first.models.single().id)
        assertEquals("next", second.models.single().id)
        assertEquals(128_000L, second.models.single().contextWindow)
    }

    @Test
    fun `a restart's catalog replaces the file's content rather than merging into it`(@TempDir dir: Path) {
        val file = dir.resolve("model-catalog.json")
        val oldRow = ModelEntry(id = "gpt-old", contextWindow = 1)
        val first = build.of(listOf(CatalogSource("codex", catalogOf(oldRow))))
        CatalogFile(file, LogSink {}).keep(first)

        val newRow = ModelEntry(id = "gpt-new", contextWindow = 1)
        val second = build.of(listOf(CatalogSource("codex", catalogOf(newRow))))
        CatalogFile(file, LogSink {}).keep(second)

        val reread = CatalogFile(file, LogSink {}).get()
        assertEquals(listOf("gpt-new"), reread.models.map { it.id })
    }

    private fun catalogOf(vararg entries: ModelEntry): ModelCatalog =
        ModelCatalog(discoveryPrefix = "test--", models = entries.toList(), defaultContextWindow = 128_000)
}
