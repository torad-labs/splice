package splice.models.catalog

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class ModelSelectionTest {
    @Test
    fun `default policy serves latest model per family for unconfigured providers`() {
        val policy = GatewayModelPolicy()
        val candidates = listOf("claude-opus-5-5", "claude-opus-4-6", "claude-sonnet-5-5")
        assertEquals(ModelServeMode.LATEST, policy.forProvider("claude").mode)
        assertEquals(
            setOf("claude-opus-5-5", "claude-sonnet-5-5"),
            ModelSelection(policy.forProvider("claude"), candidates).servedIds,
        )
    }

    @Test
    fun `all mode serves every model, overrides stay non-blocking for new API models, and latest restores default`() {
        val candidates = listOf("gpt-6.2", "gpt-6.1", "gpt-6.2-codex", "gpt-5.3-codex")
        val allPolicy = GatewayModelPolicy().withProvider("codex", ProviderModelPolicy(ModelServeMode.ALL))
        assertEquals(candidates.toSet(), ModelSelection(allPolicy.forProvider("codex"), candidates).servedIds)

        // Hiding gpt-6.2-codex in LATEST + pinning gpt-6.1 still auto-admits newly released gpt-6.3-codex.
        val overridden = allPolicy.withProvider(
            "codex",
            ProviderModelPolicy(
                ModelServeMode.LATEST,
                enabledIds = listOf("gpt-6.1"),
                disabledIds = listOf("gpt-6.2-codex"),
            ),
        )
        assertEquals(
            setOf("gpt-6.2", "gpt-6.1"),
            ModelSelection(overridden.forProvider("codex"), candidates).servedIds,
        )
        assertEquals(
            setOf("gpt-6.2", "gpt-6.1", "gpt-6.3-codex"),
            ModelSelection(overridden.forProvider("codex"), candidates + "gpt-6.3-codex").servedIds,
            "newly discovered latest model must appear automatically without editing policy",
        )

        // Legacy CUSTOM with non-empty enabled_ids never blocks newly discovered latest models.
        val legacyCustom = GatewayModelPolicy(
            providers = mapOf("codex" to ProviderModelPolicy(ModelServeMode.CUSTOM, listOf("gpt-6.1", "gpt-6.2"))),
        )
        assertEquals(
            setOf("gpt-6.1", "gpt-6.2", "gpt-6.3-codex"),
            ModelSelection(legacyCustom.forProvider("codex"), candidates + "gpt-6.3-codex").servedIds,
        )

        // Legacy CUSTOM with empty enabled_ids stays off (NONE).
        val legacyOff = GatewayModelPolicy(
            providers = mapOf("codex" to ProviderModelPolicy(ModelServeMode.CUSTOM, emptyList())),
        )
        assertEquals(emptySet<String>(), ModelSelection(legacyOff.forProvider("codex"), candidates).servedIds)

        val resetPolicy = overridden.withProvider("codex", ProviderModelPolicy(ModelServeMode.LATEST))
        assertTrue(resetPolicy.providers.isEmpty(), "resetting to LATEST clears the provider override")
        assertEquals(
            setOf("gpt-6.2", "gpt-6.2-codex"),
            ModelSelection(resetPolicy.forProvider("codex"), candidates).servedIds,
        )
    }

    @Test
    fun `latest follows the dates a provider publishes, read from its own rows`() {
        val rows = mapOf("grok-4.20" to 1_774_979_019L, "grok-4.7" to 1_790_007_541L).map { (id, created) ->
            CatalogModel("openrouter", id, id, source = buildJsonObject { put("created", created) })
        }
        val selection = ModelSelection(
            policy = ProviderModelPolicy(),
            candidateIds = rows.map { it.id },
            created = rows.associate { it.id to checkNotNull(it.created) },
        )
        assertEquals(setOf("grok-4.7"), selection.servedIds)
        assertNull(CatalogModel("openrouter", "undated", "Undated").created)
    }

    @Test
    fun `an absent pin never adds a model and custom visibility does not change the latest preview`() {
        val candidates = listOf("chat-1[1m]", "chat-2", "chat-2[500k]", "chat-3", "chat-4")
        val selection = ModelSelection(
            policy = ProviderModelPolicy(
                ModelServeMode.LATEST,
                enabledIds = listOf("chat-3", "missing", "chat-1"),
                disabledIds = listOf("chat-2", "chat-4"),
            ),
            candidateIds = candidates,
            slotIds = listOf("chat-2[1m]"),
            configuredPin = "missing",
            declaredIds = listOf("chat-1[1m]"),
        )
        assertEquals(listOf("chat-1", "chat-3"), selection.servedIds.toList())
        assertEquals(listOf("chat-1", "chat-2", "chat-4"), selection.latestIds.toList())
    }
}
