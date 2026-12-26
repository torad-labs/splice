// NEW: 2026-09-23 — `discovery = { include, exclude }` on a provider, through the REAL topology
// parser. The parser leaves out keys it does not know, so a discovery key it could not decode would
// never reach a provider of the operator's own splice.toml; the catalog
// tests build ModelDiscoveryConfig directly and cannot see that seam.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.model.DiscoveredModel
import splice.core.topology.HeadModel
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.Topology
import java.nio.file.Files
import java.nio.file.Path

class TopologyDiscoveryParseTest {

    private fun parsed(discovery: String) = TopologyLoader.parse(
        """
        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "https://openrouter.ai/api/v1"
        auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
        $discovery
        """.trimIndent(),
    )

    private fun provider(discovery: String) = parsed(discovery).providers.getValue("openrouter")

    @Test
    fun `family is a discovery key, inline or as a sub-table, and its absence keeps the other keys`() {
        val inline = provider("""discovery = { family = "vast" }""")
        assertEquals("vast", inline.family)
        assertEquals(ModelDiscoveryConfig(family = "vast"), inline.discovery)

        val table = TopologyLoader.parse(
            """
            [providers.boreal]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:8100/v1"
            auth = { kind = "api-key", env = "BOREAL_API_KEY" }

            [providers.boreal.discovery]
            include = ["boreal-*"]
            family = "vast"
            """.trimIndent(),
        ).providers.getValue("boreal")
        assertEquals(ModelDiscoveryConfig(include = listOf("boreal-*"), family = "vast"), table.discovery)

        val none = provider("""discovery = { include = ["openai/*"] }""")
        assertEquals(null, none.family)
        assertEquals(ModelDiscoveryConfig(include = listOf("openai/*")), none.discovery)
    }

    @Test
    fun `a family written at the provider's top level, where it used to live, is left out and named`() {
        val written = parsed("""family = "vast"""")
        assertEquals(null, written.providers.getValue("openrouter").family)
        assertEquals("providers.openrouter.family", written.off.single().part)
    }

    @Test
    fun `include and exclude reach the provider as written`() {
        val parsed = provider("""discovery = { include = ["openai/*", "qwen/*"], exclude = ["*:batch", "*:free"] }""")
        assertEquals(
            ModelDiscoveryConfig(include = listOf("openai/*", "qwen/*"), exclude = listOf("*:batch", "*:free")),
            parsed.discovery,
        )
        assertTrue(parsed.discovery.admits("openai/gpt-6-sol"))
        assertFalse(parsed.discovery.admits("openai/gpt-6-sol:batch"))
        assertFalse(parsed.discovery.admits("google/gemini-3-pro"))
    }

    @Test
    fun `one list alone parses, and a provider that names none admits every published model`() {
        val off = provider("""discovery = { exclude = ["*"] }""")
        assertEquals(ModelDiscoveryConfig(exclude = listOf("*")), off.discovery)
        assertEquals(ModelDiscoveryConfig(), provider("").discovery)
    }

    @Test
    fun `an explicit serve ceiling decodes independently of the compaction target`() {
        val parsed = provider(
            """extra_windows = [{ id = "synthetic-model", context_window = 400000, max_context_window = 872000 }]""",
        )
        assertEquals(400_000L, parsed.extraWindows.single().contextWindow)
        assertEquals(872_000L, parsed.extraWindows.single().maxContextWindow)
        val none = parsed(
            """extra_windows = [{ id = "synthetic-model", context_window = 400000, max_context_window = 0 }]""",
        )
        assertTrue(none.providers.isEmpty(), "a ceiling of nothing serves nothing")
        assertEquals(listOf("providers.openrouter"), none.off.map { it.part })
    }

    @Test
    fun `tier mappings reject unknown repeated and competing tiers and accept one model behind two`() {
        val invalid = listOf(
            """model_slots = { unknown = "m1" }""",
            """model_slots = { opus = "" }""",
            """model_slots = { opus = "m1", OPUS = "m2" }""",
            """model_slots = { opus = "m1", opus = "m2" }""",
            """model_slots = { "opus" = "m1", 'opus' = "m2" }""",
            """model_slots = { opus = "m1" }
               model_slots = { sonnet = "m2" }""",
            """[heads.one.model_slots]
               opus = "m1"
               opus = "m2" """,
        )
        invalid.forEach { extra ->
            val read = withHead(extra)
            assertTrue(read.heads.isEmpty(), extra)
            assertEquals(setOf("heads.one"), read.off.map { it.part }.toSet(), extra)
            assertEquals(setOf("p"), read.providers.keys, extra)
        }
        val mixed = withHead(
            """models = [{ id = "m1", slot = "opus" }]
                   model_slots = { sonnet = "m1" }""",
        ).off.single().text()
        assertTrue(mixed.contains("keep") && mixed.contains("model_slots"), mixed)
        // One model behind two tiers is a declaration, not a repeat (2026-10-15).
        val shared = withHead("""model_slots = { opus = "m1", sonnet = "m1" }""").heads.getValue("one")
        assertEquals(mapOf("opus" to "m1", "sonnet" to "m1"), shared.tierModels())
    }

    @Test
    fun `quoted tier keys normalize like bare keys without restricting the catalog`() {
        for (declaration in listOf(
            """model_slots = { "Opus" = "m1", 'sonnet' = "m2" }""",
            """[heads.one.model_slots]
               "Opus" = "m1"
               'sonnet' = "m2" """,
        )) {
            val topology = withHead(declaration)
            val head = topology.heads.getValue("one")
            val catalog = topology.providers.getValue("p").catalogFor(head, discovered = listOf(DiscoveredModel("m2")))
            assertEquals(mapOf("opus" to "m1", "sonnet" to "m2"), head.tierModels())
            assertEquals(emptyMap<String, String>(), catalog.unmappedTiers)
        }
    }

    @Test
    fun `mapped tiers require a declared or discovered served id`() {
        val topology = withHead("""model_slots = { opus = "m1", sonnet = "m2" }""")
        val head = topology.heads.getValue("one")
        val provider = topology.providers.getValue("p")
        assertEquals(listOf("m1"), provider.catalogFor(head).models.map { it.id })
        val unlisting = provider.copy(discovery = ModelDiscoveryConfig(exclude = listOf("*")))
        val failure = assertThrows<IllegalArgumentException> { unlisting.catalogFor(head) }
        assertTrue(failure.message.orEmpty().contains("model_slots.sonnet"), failure.message)
        val catalog = provider.catalogFor(head, discovered = listOf(DiscoveredModel("m2")))
        assertEquals(listOf("m1", "m2"), catalog.models.map { it.id })
        assertEquals(mapOf("opus" to "m1", "sonnet" to "m2"), head.tierModels())
    }

    @Test
    fun `separate tiers respect an explicit serving allowlist`() {
        val topology = withHead(
            """models = [{ id = "m1" }]
               model_slots = { opus = "m1" }""",
        )
        val head = topology.heads.getValue("one")
        val provider = topology.providers.getValue("p")
        assertEquals(mapOf("opus" to "m1"), head.tierModels())
        assertEquals(
            listOf("m1"),
            provider.catalogFor(head, discovered = listOf(DiscoveredModel("m2"))).models.map { it.id },
        )
        assertThrows<IllegalArgumentException> {
            provider.catalogFor(
                head.copy(modelSlots = mapOf("opus" to "m2")),
                discovered = listOf(DiscoveredModel("m2")),
            )
        }
    }

    @Test
    fun `first selects a published model in endpoint order after filters and the head allowlist`() {
        val topology = withHead(
            """models = [{ id = "m1" }, { id = "m2" }, { id = "m3" }]
               model_slots = { opus = "@first", haiku = "m1" }""",
        )
        val head = topology.heads.getValue("one").copy(pinnedModel = "@first")
        val provider = topology.providers.getValue("p")
            .copy(discovery = ModelDiscoveryConfig(exclude = listOf("m3")))
        val catalog = provider.catalogFor(
            head,
            discovered = listOf("other", "m3", "m2", "m1").map(::DiscoveredModel),
        )
        assertEquals("m2", catalog.pinnedModel)
        assertEquals(mapOf("opus" to "m2", "haiku" to "m1"), catalog.client.tierModels)
        assertFalse(catalog.contains("@first"))

        val kept = provider.catalogFor(head, discovered = listOf(DiscoveredModel("m2")), liveDiscovered = emptyList())
        assertTrue(kept.contains("m2"), "keep an explicit model available as before")
        assertEquals("", kept.pinnedModel, "a kept list cannot pick the live default")
        val empty = provider.catalogFor(head)
        assertEquals("", empty.pinnedModel)
        assertEquals(mapOf("haiku" to "m1"), empty.client.tierModels)
    }

    @Test
    fun `an allowlist cannot turn the first selector into a model the provider never published`() {
        val topology = withHead("""models = [{ id = "@first" }, { id = "m1" }]""")
        val provider = topology.providers.getValue("p")
        val head = topology.heads.getValue("one").copy(pinnedModel = "@first")
        val ordinary = provider.catalogFor(head, discovered = listOf(DiscoveredModel("m1")))
        assertEquals(listOf("m1"), ordinary.availableModelIds())
        assertEquals("m1", ordinary.pinnedModel)

        val published = provider.catalogFor(
            head,
            discovered = listOf(DiscoveredModel("@first"), DiscoveredModel("m1")),
        )
        assertTrue(published.contains("@first"), "a real published ID can still be picked explicitly")
        assertEquals("m1", published.pinnedModel)
    }

    @Test
    fun `an authoritative catalog greets only the live model even with declared and kept rows`() {
        val topology = withHead("""model_slots = { opus = "@first" }""")
        val provider = topology.providers.getValue("p")
        val head = topology.heads.getValue("one").copy(pinnedModel = "@first")
        val retained = listOf(DiscoveredModel("m1"), DiscoveredModel("kept"))
        val pending = provider.catalogFor(
            head,
            discovered = retained,
            liveDiscovered = emptyList(),
            publishedOnly = true,
        )
        assertFalse(pending.client.open)
        assertEquals(emptyList<String>(), pending.availableModelIds())
        assertEquals("", pending.pinnedModel)
        val live = listOf(DiscoveredModel("@first"), DiscoveredModel("new"), DiscoveredModel("m1"))
        val catalog = provider.catalogFor(head, discovered = live, publishedOnly = true)
        assertEquals(listOf("@first", "new", "m1"), catalog.availableModelIds())
        assertEquals("new", catalog.pinnedModel)
        assertEquals(mapOf("opus" to "new"), catalog.client.tierModels)
        assertFalse(catalog.contains("kept"))

        val restricted = provider.catalogFor(
            head.copy(models = listOf(HeadModel("m1"))),
            discovered = live,
            publishedOnly = true,
        )
        assertEquals(listOf("m1"), restricted.availableModelIds())
        assertEquals("m1", restricted.pinnedModel)
        val invalid = head.copy(models = listOf(HeadModel("m1"), HeadModel("m1")))
        assertThrows<IllegalArgumentException> { provider.catalogFor(invalid, publishedOnly = true) }
    }

    @Test
    fun `flat chat quirks preserve explicit false and still read the retired effort ceiling`() {
        val quirks = provider(
            """quirks = { replay_reasoning = false, reasoning_effort = true, effort_ceiling = "max" }""",
        ).quirks
        assertEquals(false, quirks.replayReasoning)
        assertEquals(true, quirks.reasoningEffort)
        assertEquals("max", quirks.effortCeiling)
        assertEquals(null, provider("").quirks.replayReasoning)
    }

    @Test
    fun `local discovery is explicit and first cannot stand for a declared-only model`(@TempDir dir: Path) {
        val baseline = """
            [providers.box]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:8099/v1"
            local = true
            auth = { kind = "api-key", env = "FIXTURE_KEY" }
            pinned_model = "@first"
            model_slots = { opus = "@first" }
        """.trimIndent()
        val file = dir.resolve("splice.toml")
        fun boot(config: String): Topology = TopologyLoader.loadForBoot(Files.writeString(file, config)).topology
        val off = boot(baseline).off.single()
        assertTrue(off.part == "providers.box" && "@first" in off.reason, off.text())
        val provider = boot(
            baseline + "\ndiscovery = { local = true }\nquirks = { replay_reasoning = false }",
        ).providers.getValue("box")
        assertEquals("@first", provider.pinnedModel)
        assertEquals(mapOf("opus" to "@first"), provider.tierModels)
        val excluded = boot(baseline + "\ndiscovery = { local = true, exclude = [\"*\"] }")
        assertEquals(listOf("providers.box"), excluded.off.map { it.part })
    }

    private fun withHead(extra: String): Topology = TopologyLoader.parse(
        """
        [providers.p]
        dialect = "openai-chat"
        base_url = "https://example.invalid/v1"
        auth = { kind = "api-key", env = "FIXTURE_KEY" }
        models = [{ id = "m1", context_window = 64000 }]
        [heads.one]
        provider = "p"
        port = 3105
        discovery_prefix = "claude-one--"
        pinned_model = "m1"
        ${extra.trimIndent()}
        """.trimIndent(),
    )
}
