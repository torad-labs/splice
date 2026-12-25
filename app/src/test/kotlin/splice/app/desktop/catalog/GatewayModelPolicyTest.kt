package splice.app.desktop.catalog

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ServedProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaFull
import splice.desktop.ProviderLogin
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.GatewayModelPolicyStore
import splice.desktop.catalog.ModelDiscovery
import splice.desktop.catalog.SelectorAliases
import splice.head.GatewayTurn
import splice.models.catalog.CatalogModel
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ModelServeMode
import splice.models.catalog.ProviderCatalog
import splice.models.catalog.ProviderModelPolicy
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal class GatewayModelPolicyTest {
    @TempDir
    lateinit var tmp: Path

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
        val file = stateDir.resolve("gateway-models.json")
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
            catalog = ProviderCatalog(models = facts),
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
        val rows = ids.map { id -> DoorModel("claude--$id", id, "claude", id, discovered = true) }
        val policy = GatewayModelPolicy()
        assertEquals(
            setOf("claude-opus-4-6", "claude-opus-5-5", "claude-sonnet-5-5"),
            advertised(subscription, rows, policy),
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
            advertised(subscription, rows, hidden),
            "explicit disabledIds hide even slotted or latest models",
        )
    }

    @Test
    fun `latest mode collapses auto-discovered non-login provider models unless explicitly declared`() {
        val ids = listOf("mock-chat", "mock-chat-2", "mock-chat-2-big")
        val discoveredProvider = policyProvider(key = "openrouter", ids = ids, usesLogin = false)
        val rows = ids.map { id -> DoorModel("openrouter--$id", id, "openrouter", id, discovered = true) }
        assertEquals(setOf("mock-chat-2", "mock-chat-2-big"), advertised(discoveredProvider, rows))
        assertEquals(ids.toSet(), advertised(discoveredProvider, rows.map { it.copy(discovered = false) }))
    }

    @Test
    fun `only a present explicit pin keeps an older version in latest and custom can hide the pin`() {
        val ids = listOf("coder-1", "coder-2", "coder-3")
        val provider = policyProvider(
            key = "work",
            ids = ids,
            usesLogin = true,
            configuredPinnedModel = "coder-2[1m]",
            tiers = mapOf("opus" to "absent"),
        )
        val rows = ids.map { DoorModel("work--$it", it, "work", it, discovered = true) }
        assertEquals(setOf("coder-2", "coder-3"), advertised(provider, rows))
        val custom = GatewayModelPolicy().withProvider(
            "work",
            ProviderModelPolicy(
                ModelServeMode.LATEST,
                enabledIds = listOf("coder-1[500k]", "absent"),
                disabledIds = listOf("coder-2", "coder-3"),
            ),
        )
        assertEquals(setOf("coder-1"), advertised(provider, rows, custom))
    }

    /** xAI's 4.20 came out before its 4.7, which the numbers alone say the other way round. The picker puts the lab's
     *  name another way (ClientModelNames), so grok-4.7 is listed as xai-4.7. */
    @Test
    fun `latest mode lists the version the provider dates newest, not the one with the larger number`() {
        val released = mapOf("grok-4.20" to 1_774_979_019L, "grok-4.7" to 1_790_007_541L)
        val provider = policyProvider(key = "openrouter", ids = released.keys.toList(), usesLogin = false)
        val rows = released.keys.map { DoorModel("openrouter--$it", it, "openrouter", it, discovered = true) }
        assertEquals(setOf("xai-4.7"), advertised(provider, rows, released = released))
    }

    private fun advertised(
        provider: ServedProvider,
        rows: List<DoorModel>,
        policy: GatewayModelPolicy = GatewayModelPolicy(),
        released: Map<String, Long> = emptyMap(),
    ): Set<String> {
        val facts = rows.map { row ->
            val source = released[row.upstream]?.let { buildJsonObject { put("created", it) } }
            CatalogModel(provider.key, row.upstream, row.label, source = source)
        }
        val lineup = DesktopLineup(
            providers = listOf(provider),
            models = rows,
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf(provider.key)),
            catalog = ProviderCatalog(facts),
            modelPolicy = policy,
        )
        return DoorCatalog(lineup).picker().mapTo(mutableSetOf()) { it.model.substringAfter("--") }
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
