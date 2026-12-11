package splice.app.desktop.catalog

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ProviderLogin
import splice.app.provider.ServedProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal class GatewayModelPolicyTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `default policy serves latest model per family for unconfigured providers`() {
        val policy = GatewayModelPolicy()
        val candidates = listOf("claude-opus-5-5", "claude-opus-4-6", "claude-sonnet-5-5")
        assertEquals(ModelServeMode.LATEST, policy.forProvider("claude").mode)
        assertEquals(setOf("claude-opus-5-5", "claude-sonnet-5-5"), policy.servedIds("claude", candidates))
    }

    @Test
    fun `all mode serves every model, overrides stay non-blocking for new API models, and latest restores default`() {
        val candidates = listOf("gpt-6.2", "gpt-6.1", "gpt-6.2-codex", "gpt-5.3-codex")
        val allPolicy = GatewayModelPolicy().withProvider("codex", ProviderModelPolicy(ModelServeMode.ALL))
        assertEquals(candidates.toSet(), allPolicy.servedIds("codex", candidates))

        // Hiding gpt-6.2-codex in LATEST + pinning gpt-6.1 still auto-admits newly released gpt-6.3-codex.
        val overridden = allPolicy.withProvider(
            "codex",
            ProviderModelPolicy(
                ModelServeMode.LATEST,
                enabledIds = listOf("gpt-6.1"),
                disabledIds = listOf("gpt-6.2-codex"),
            ),
        )
        assertEquals(setOf("gpt-6.2", "gpt-6.1"), overridden.servedIds("codex", candidates))
        assertEquals(
            setOf("gpt-6.2", "gpt-6.1", "gpt-6.3-codex"),
            overridden.servedIds("codex", candidates + "gpt-6.3-codex"),
            "newly discovered latest model must appear automatically without editing policy",
        )

        // Legacy CUSTOM with non-empty enabled_ids never blocks newly discovered latest models.
        val legacyCustom = GatewayModelPolicy(
            providers = mapOf("codex" to ProviderModelPolicy(ModelServeMode.CUSTOM, listOf("gpt-6.1", "gpt-6.2"))),
        )
        assertEquals(
            setOf("gpt-6.1", "gpt-6.2", "gpt-6.3-codex"),
            legacyCustom.servedIds("codex", candidates + "gpt-6.3-codex"),
        )

        // Legacy CUSTOM with empty enabled_ids stays off (NONE).
        val legacyOff = GatewayModelPolicy(
            providers = mapOf("codex" to ProviderModelPolicy(ModelServeMode.CUSTOM, emptyList())),
        )
        assertEquals(emptySet<String>(), legacyOff.servedIds("codex", candidates))

        val resetPolicy = overridden.withProvider("codex", ProviderModelPolicy(ModelServeMode.LATEST))
        assertTrue(resetPolicy.providers.isEmpty(), "resetting to LATEST clears the provider override")
        assertEquals(setOf("gpt-6.2", "gpt-6.2-codex"), resetPolicy.servedIds("codex", candidates))
    }

    @Test
    fun `policy store persists owner-only JSON and reloads across instances`() {
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val store = GatewayModelPolicyStore(stateDir) {}
        assertTrue(store.get().providers.isEmpty(), "absent file starts with default LATEST policy")

        store.update { current ->
            current
                .withProvider(
                    "claude",
                    ProviderModelPolicy(ModelServeMode.ALL, disabledIds = listOf("claude-opus-4-6")),
                )
                .withProvider(
                    "codex",
                    ProviderModelPolicy(ModelServeMode.LATEST, enabledIds = listOf("gpt-6.1")),
                )
                .withProvider("kimi", ProviderModelPolicy(ModelServeMode.NONE))
        }
        val file = stateDir.resolve(GATEWAY_MODELS_FILE)
        assertTrue(Files.isRegularFile(file))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))

        val reloaded = GatewayModelPolicyStore(stateDir) {}.get()
        assertEquals(ModelServeMode.ALL, reloaded.forProvider("claude").mode)
        assertEquals(listOf("claude-opus-4-6"), reloaded.forProvider("claude").disabledIds)
        assertEquals(ModelServeMode.LATEST, reloaded.forProvider("codex").mode)
        assertEquals(listOf("gpt-6.1"), reloaded.forProvider("codex").enabledIds)
        assertEquals(ModelServeMode.NONE, reloaded.forProvider("kimi").mode)
        assertEquals(ModelServeMode.LATEST, reloaded.forProvider("grok").mode)
        assertFalse("grok" in reloaded.providers)
    }

    @Test
    fun `latest mode preserves configured tier slots, explicit pins, and declared static models on door and desktop`() {
        val ids = listOf("mock-chat", "mock-chat-2", "mock-chat-2-big")
        val realinfer = policyProvider(
            key = "realinfer",
            ids = ids,
            usesLogin = false,
            tiers = mapOf("opus" to "mock-chat", "sonnet" to "mock-chat-2-big", "haiku" to "mock-chat-2"),
            configuredPinnedModel = "mock-chat",
        )
        val doorModels = ids.map { DoorModel("realinfer--$it", it, "realinfer", it, discovered = false) }
        val facts = ids.map { CatalogModel(provider = "realinfer", id = it, label = it, contextWindow = 220_000) }
        val lineup = DesktopLineup(
            providers = listOf(realinfer),
            models = doorModels,
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf("realinfer")),
            catalog = ProviderCatalog(models = facts, modelPolicy = GatewayModelPolicy()),
        )
        val doorCatalog = DoorCatalog(lineup)
        val gatewayIds = doorCatalog.discovery(surface = ModelDiscovery.GATEWAY)["data"]
            ?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
        val desktopIds = doorCatalog.discovery(surface = ModelDiscovery.DESKTOP)["data"]
            ?.jsonArray.orEmpty().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }

        assertTrue(gatewayIds.any { it.endsWith("--mock-chat") }, "gateway discovery dropped mock-chat: $gatewayIds")
        assertTrue(desktopIds.any { it.endsWith("--mock-chat") }, "desktop discovery dropped mock-chat: $desktopIds")
        assertEquals(3, doorCatalog.served.size, "all configured realinfer models should remain served")
    }

    @Test
    fun `latest mode preserves explicit slot on login provider while collapsing unslotted older versions`() {
        val ids = listOf(
            "claude-opus-4-5",
            "claude-opus-4-6",
            "claude-opus-5-5",
            "claude-sonnet-4-6",
            "claude-sonnet-5-5",
        )
        val subscription = policyProvider(
            key = "claude",
            ids = ids,
            usesLogin = true,
            tiers = mapOf("opus" to "claude-opus-4-6"),
            configuredPinnedModel = null,
        )
        assertEquals("claude-opus-4-5", subscription.pinnedModel, "fallback pinnedModel should be the first listed id")
        val servedModels = ids.map { id ->
            ServedModel(
                fact = CatalogModel(provider = "claude", id = id, label = id, contextWindow = 200_000),
                provider = subscription,
                rows = listOf(DoorModel("claude--$id", id, "claude", id, discovered = true)),
                claude = id,
            )
        }
        val policy = GatewayModelPolicy()
        assertEquals(
            setOf("claude-opus-4-6", "claude-opus-5-5", "claude-sonnet-5-5"),
            policy.servedIds(subscription, servedModels),
            "explicit slot is kept, fallback pinnedModel is not leaked, and unslotted older versions collapse",
        )
        val hidden = policy.withProvider(
            "claude",
            ProviderModelPolicy(
                ModelServeMode.LATEST,
                disabledIds = listOf("claude-opus-4-6", "claude-sonnet-5-5"),
            ),
        )
        assertEquals(
            setOf("claude-opus-5-5"),
            hidden.servedIds(subscription, servedModels),
            "explicit disabledIds hide even slotted or latest models",
        )
    }

    @Test
    fun `latest mode collapses auto-discovered non-login provider models unless explicitly declared`() {
        val ids = listOf("mock-chat", "mock-chat-2", "mock-chat-2-big")
        val discoveredProvider = policyProvider(key = "openrouter", ids = ids, usesLogin = false)
        val discoveredModels = ids.map { id ->
            ServedModel(
                fact = CatalogModel(provider = "openrouter", id = id, label = id, contextWindow = 200_000),
                provider = discoveredProvider,
                rows = listOf(DoorModel("openrouter--$id", id, "openrouter", id, discovered = true)),
                claude = null,
            )
        }
        val declaredModels = ids.map { id ->
            ServedModel(
                fact = CatalogModel(provider = "openrouter", id = id, label = id, contextWindow = 200_000),
                provider = discoveredProvider,
                rows = listOf(DoorModel("openrouter--$id", id, "openrouter", id, discovered = false)),
                claude = null,
            )
        }
        val policy = GatewayModelPolicy()
        assertEquals(setOf("mock-chat-2", "mock-chat-2-big"), policy.servedIds(discoveredProvider, discoveredModels))
        assertEquals(ids.toSet(), policy.servedIds(discoveredProvider, declaredModels))
    }

    private fun policyProvider(
        key: String,
        ids: List<String>,
        usesLogin: Boolean,
        tiers: Map<String, String> = emptyMap(),
        configuredPinnedModel: String? = null,
    ): ServedProvider = PolicyTestProvider(
        key = key,
        catalog = ModelCatalog(
            discoveryPrefix = "$key--",
            models = ids.map { ModelEntry(it, it, contextWindow = 220_000) },
            defaultContextWindow = 220_000,
        ),
        usesLogin = usesLogin,
        tiers = tiers,
        pinnedModel = configuredPinnedModel ?: ids.firstOrNull(),
        configuredPinnedModel = configuredPinnedModel,
    )
}

private class PolicyTestProvider(
    override val key: String,
    override val catalog: ModelCatalog,
    override val usesLogin: Boolean,
    override val tiers: Map<String, String>,
    override val pinnedModel: String?,
    override val configuredPinnedModel: String?,
) : ServedProvider {
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 0
    override val requestReadTimeoutMs: Long = 0

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("policy test serves no turn")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("policy test counts no turn")
}
