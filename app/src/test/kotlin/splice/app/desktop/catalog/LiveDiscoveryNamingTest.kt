package splice.app.desktop.catalog

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.DoorAsk
import splice.app.desktop.DoorRouting
import splice.app.provider.ProviderLogin
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.model.CatalogWindows
import splice.core.model.ClientModelNames
import splice.core.model.ClientModelPolicy
import splice.core.model.LiveWindows
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ReadableIds
import splice.core.usage.QuotaFull
import splice.head.GatewayTurn
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ModelServeMode
import splice.models.catalog.ProviderModelPolicy
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

internal class LiveDiscoveryNamingTest {
    @TempDir
    lateinit var tmp: Path

    private val grok = ModelEntry("grok-4.7", contextWindow = 128_000, discovered = true)
    private val bare = ModelEntry("4.7", contextWindow = 64_000, discovered = true)

    @Test
    fun `a published exact selector beats another providers whole readable alias`() = runBlocking {
        val codex = provider("codex", grok.copy(id = "gpt-6.2-sol"))
        val oai = provider("oai", bare.copy(id = "oai-6.2-sol"))
        for (order in listOf(listOf(codex, oai), listOf(oai, codex))) {
            val lineup = door(order).published()
            val ids = lineup.ids()
            assertEquals(setOf("claude-oai--6.2-sol", "claude-oai--oai-6.2-sol"), ids)
            lineup.checkRoute("claude-oai--oai-6.2-sol", "oai", "oai-6.2-sol", 64_000)
            lineup.checkRoute("claude-oai--6.2-sol", "codex", "gpt-6.2-sol", 128_000)
        }
    }

    @Test
    fun `legacy and explicit prefixes can name a short readable model on the selected provider`() = runBlocking {
        val xai = provider("xai", grok)
        val original = door(listOf(xai)).published()
        original.checkRoute("claude-grok--4.7", "xai", grok.id, 128_000, "claude-xai--4.7")
        val alternate = provider("xai-alt", grok.copy(contextWindow = 96_000))
        val redirected = door(listOf(xai, alternate), mapOf("claude-grok--" to "xai-alt")).published()
        redirected.checkRoute("claude-grok--4.7", "xai-alt", grok.id, 96_000, "claude-xai-alt--4.7")
    }

    @Test
    fun `an upgrade keeps the first published owner of a short selector`() = runBlocking {
        java.nio.file.Files.writeString(
            tmp.resolve("model-catalog.json"),
            """{"models":[{"provider":"codex","id":"grok-4.7","label":"First"},
                {"provider":"codex","id":"gpt-4.7","label":"Second"}]}""",
        )
        val gpt = bare.copy(id = "gpt-4.7")
        val lineup = door(listOf(provider("codex", gpt, grok))).published()
        lineup.checkRoute("claude-oai--4.7", "codex", grok.id, 128_000)
        lineup.checkRoute("claude-oai--oai-4.7", "codex", gpt.id, 64_000)
    }

    @Test
    fun `a cold roster with no previous publication keeps the literal selector`() = runBlocking {
        val lineup = door(listOf(provider("xai", grok, bare))).published()
        lineup.checkRoute("claude-xai--4.7", "xai", bare.id, 64_000)
        lineup.checkRoute("claude-grok--4.7", "xai", bare.id, 64_000, "claude-xai--4.7")
    }

    @Test
    fun `a resumed selector keeps its model and window when a literal namesake appears`() = runBlocking {
        var current = provider("xai", grok).catalog
        val live = current.copy(windows = CatalogWindows(liveWindows = LiveWindows { current }))
        val running = door(listOf(LiveNamingProvider("xai", live)))
        val first = running.published().ids().single()
        assertEquals("claude-xai--4.7", first)

        current = current.copy(models = listOf(bare, grok))
        val both = running.published()
        both.checkRoute(first, "xai", grok.id, 128_000)
        val second = (both.ids() - first).single()
        both.checkRoute(second, "xai", bare.id, 64_000)
        both.checkRoute("claude-grok--4.7", "xai", bare.id, 64_000, second)

        // Reopen the same catalog file with fresh providers, no in-memory name assignments and reversed order.
        val resumed = door(listOf(provider("xai", grok, bare))).published()
        resumed.checkRoute(first, "xai", grok.id, 128_000)
        resumed.checkRoute(second, "xai", bare.id, 64_000)
        assertEquals(setOf(first, second), resumed.ids())
        val absent = door(listOf(provider("xai", bare))).published()
        assertEquals(setOf(second), absent.ids())
        assertNull(absent.find(first))
        assertTrue(!absent.providers.single().catalog.contains(first))
        val restarted = current.copy(windows = CatalogWindows(liveWindows = LiveWindows { current }))
        val returned = door(listOf(LiveNamingProvider("xai", restarted))).published()
        returned.checkRoute(first, "xai", grok.id, 128_000)
        returned.checkRoute(second, "xai", bare.id, 64_000)
    }

    @Test
    fun `the first login after signed-out restarts respects an ordinary published selector`() = runBlocking {
        val original = door(listOf(provider("xai", grok))).published().ids().single()
        checkReentry(original)
    }

    @Test
    fun `both disambiguated selectors survive signed-out restarts and withdrawal`() = runBlocking {
        val original = door(listOf(provider("xai", grok))).published().ids().single()
        val expanded = door(listOf(provider("xai", grok, bare))).published()
        val second = (expanded.ids() - original).single()
        expanded.checkRoute(original, "xai", grok.id, 128_000)
        expanded.checkRoute(second, "xai", bare.id, 64_000)
        checkReentry(original, second)
    }

    @Test
    fun `a disambiguated whole-alias override never steals the original model alias on restart or withdrawal`() =
        runBlocking {
            val literalWhole = ModelEntry("xai-4.7", contextWindow = 64_000, discovered = true)
            var current = provider("xai", grok).catalog
            val live = current.copy(windows = CatalogWindows(liveWindows = LiveWindows { current }))
            val running = door(listOf(LiveNamingProvider("xai", live)))
            assertEquals(setOf("claude-xai--4.7"), running.published().ids())

            current = current.copy(models = listOf(grok, literalWhole))
            val both = running.published()
            assertEquals(setOf("claude-xai--4.7", "claude-xai--xai-4.7-2"), both.ids())
            both.checkRoute("claude-xai--xai-4.7", "xai", grok.id, 128_000, "claude-xai--4.7")
            both.checkRoute("claude-xai--xai-4.7-2", "xai", literalWhole.id, 64_000)

            // Restart with the disambiguated model listed before grok-4.7.
            val restarted = door(listOf(provider("xai", literalWhole, grok))).published()
            assertEquals(setOf("claude-xai--4.7", "claude-xai--xai-4.7-2"), restarted.ids())
            restarted.checkRoute("claude-xai--xai-4.7", "xai", grok.id, 128_000, "claude-xai--4.7")
            restarted.checkRoute("claude-xai--xai-4.7-2", "xai", literalWhole.id, 64_000)

            // Restart after grok-4.7 is withdrawn: xai-4.7 keeps -2 and cannot take grok-4.7's whole alias.
            val withdrawn = door(listOf(provider("xai", literalWhole))).published()
            assertEquals(setOf("claude-xai--xai-4.7-2"), withdrawn.ids())
            assertNull(withdrawn.find("claude-xai--xai-4.7"))
            withdrawn.checkRoute("claude-xai--xai-4.7-2", "xai", literalWhole.id, 64_000)
        }

    @Test
    fun `pending desktop-only providers keep saved selectors across startup before async join`() = runBlocking {
        val modelA = ModelEntry("gemini-4-neon", contextWindow = 128_000, discovered = true)
        val modelB = ModelEntry("gem-4-neon", contextWindow = 64_000, discovered = true)
        var joined: List<ServedProvider> = listOf(provider("antigravity", modelA))
        val desktopOnly = object : ServingProviders {
            override fun invoke(): List<ServedProvider> = joined
            override fun pendingKeys(): Set<String> = if (joined.isEmpty()) setOf("antigravity") else emptySet()
        }
        fun desktopDoor() = DesktopProviders(
            ServingProviders { emptyList() },
            desktopOnly,
            SelectorAliases(listOf("antigravity")),
            PublishedCatalog(CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined),
            GatewayModelPolicySource {
                GatewayModelPolicy(providers = mapOf("antigravity" to ProviderModelPolicy(ModelServeMode.ALL)))
            },
        )
        val firstDoor = desktopDoor()
        val firstId = firstDoor.published().ids().single()
        joined = listOf(provider("antigravity", modelA, modelB))
        val both = firstDoor.published()
        assertEquals(modelA.id, both.findDesktopOnly(firstId)?.second?.upstream)
        val secondId = (both.ids() - firstId).single()

        // Simulate daemon restart: initial publish runs before Antigravity joins.
        joined = emptyList()
        val restarted = desktopDoor()
        assertTrue(restarted.published().ids().isEmpty())

        // Antigravity joins asynchronously and republishes with reversed roster order.
        joined = listOf(provider("antigravity", modelB, modelA))
        val afterJoin = restarted.published()
        assertEquals(setOf(firstId, secondId), afterJoin.ids())
        assertEquals(modelA.id, afterJoin.findDesktopOnly(firstId)?.second?.upstream)
        assertEquals(modelB.id, afterJoin.findDesktopOnly(secondId)?.second?.upstream)
    }

    @Test
    fun `a provider returning after failed assembly keeps the published selector`() = runBlocking {
        val original = door(listOf(provider("xai", grok))).published().ids().single()
        door(emptyList(), unbuilt = mapOf("xai" to "unavailable")).published().checkAbsent(original)
        val recovered = door(listOf(provider("xai", bare, grok))).published()
        recovered.checkRoute(original, "xai", grok.id, 128_000)
    }

    @Test
    fun `removing a provider releases its reserved selectors`() = runBlocking {
        val original = door(listOf(provider("xai", grok))).published().ids().single()
        val hidden = provider("xai", grok, bare).apply { signedIn = false }
        door(listOf(hidden)).published().checkAbsent(original)
        door(emptyList()).published().checkAbsent(original)
        val added = door(listOf(provider("xai", grok, bare))).published()
        added.checkRoute(original, "xai", bare.id, 64_000)
    }

    @Test
    fun `a selector or readable name a provider owns is never served by another provider's raw id while it is away`() =
        runBlocking {
            // A provider passing another door's models through lists them by that door's selectors.
            val passThrough = provider("torad", ModelEntry("claude-xai--4.7", contextWindow = 500_000))
            val signedOut = provider("xai", grok).apply { signedIn = false }
            val away = door(listOf(signedOut, passThrough)).published()
            assertNull(away.find("claude-xai--4.7"))
            val unbuilt = door(listOf(passThrough), unbuilt = mapOf("xai" to "unavailable")).published()
            assertNull(unbuilt.find("claude-xai--4.7"))
            // A readable name outside the provider's own prefix (codex publishes claude-oai--) is reserved the same way.
            val codexAway = provider("codex", grok.copy(id = "gpt-6.2-sol")).apply { signedIn = false }
            val oaiThrough = provider("torad", ModelEntry("claude-oai--6.2-sol", contextWindow = 400_000))
            assertNull(door(listOf(codexAway, oaiThrough)).published().find("claude-oai--6.2-sol"))
            val (served, row) = requireNotNull(away.find("claude-torad--claude-xai--4.7"))
            assertEquals("torad" to "claude-xai--4.7", served.key to row.upstream)
            door(listOf(provider("xai", grok), passThrough)).published()
                .checkRoute("claude-xai--4.7", "xai", grok.id, 128_000)
        }

    @Test
    fun `a readable name restored from the last publication stays reserved while its provider is away`() =
        runBlocking {
            val policy = ClientModelPolicy(readable = ReadableIds("claude-k--", strip = "kimi-"), dynamicRoster = true)
            val k3 = ModelEntry("kimi-k3", contextWindow = 256_000)
            val before = LiveNamingProvider("kimi", ModelCatalog("claude-kimi--", listOf(k3), 32_000, client = policy))
            door(listOf(before)).published()
            val name = before.catalog.names.nameOf("kimi-k3")
            assertEquals("claude-k--k3", name)
            // After a restart the signed-out provider lists nothing: only model-catalog.json still holds its names.
            val away = LiveNamingProvider("kimi", ModelCatalog("claude-kimi--", emptyList(), 32_000, client = policy))
                .apply { signedIn = false }
            val through = provider("torad", ModelEntry(name, contextWindow = 256_000))
            val lineup = door(listOf(away, through)).published()
            assertNull(lineup.find(name))
            // A team caller allowed both providers reads the same door through serving().
            assertNull(lineup.serving { true }.find(name))
        }

    @Test
    fun `a caller not offered a provider never gets its readable names from another provider's raw id`() = runBlocking {
        val codex = provider("codex", grok.copy(id = "gpt-6.2-sol"))
        val passThrough = provider("torad", ModelEntry("claude-oai--6.2-sol", contextWindow = 400_000))
        val team = door(listOf(codex, passThrough)).published().serving { it.key == "torad" }
        assertNull(team.find("claude-oai--6.2-sol"))
        // One that is away and not offered keeps them the same way.
        val away = provider("codex", grok.copy(id = "gpt-6.2-sol")).apply { signedIn = false }
        val awayTeam = door(listOf(away, passThrough)).published().serving { it.key == "torad" }
        assertNull(awayTeam.find("claude-oai--6.2-sol"))
        val (served, row) = requireNotNull(team.find("claude-torad--claude-oai--6.2-sol"))
        assertEquals("torad" to "claude-oai--6.2-sol", served.key to row.upstream)
    }

    private suspend fun checkReentry(original: String, previousSecond: String? = null) {
        val hidden = provider("xai", grok).apply { signedIn = false }
        val beforeRestart = door(listOf(hidden))
        repeat(2) { beforeRestart.published().checkAbsent(original, previousSecond) }

        var current = provider("xai", bare, grok).catalog
        val live = current.copy(windows = CatalogWindows(liveWindows = LiveWindows { current }))
        val returning = LiveNamingProvider("xai", live).apply { signedIn = false }
        val restarted = door(listOf(returning))
        repeat(2) { restarted.published().checkAbsent(original, previousSecond) }

        returning.signedIn = true
        // A request can see the credential before the next publication updates discovery.
        val first = restarted.lineup()
        first.checkRoute(original, "xai", grok.id, 128_000)
        previousSecond?.let { first.checkRoute(it, "xai", bare.id, 64_000) }
        val visible = restarted.published()
        val second = (visible.ids() - original).single()
        if (previousSecond != null) assertEquals(previousSecond, second)
        for (lineup in listOf(visible, restarted.lineup(), restarted.published())) {
            assertEquals(setOf(original, second), lineup.ids())
            lineup.checkRoute(original, "xai", grok.id, 128_000)
            lineup.checkRoute(second, "xai", bare.id, 64_000)
        }
        current = current.copy(models = listOf(bare))
        val withdrawn = restarted.published()
        assertEquals(setOf(second), withdrawn.ids())
        assertNull(withdrawn.find(original))
        assertTrue(!live.contains(original))
        withdrawn.checkRoute(second, "xai", bare.id, 64_000)
    }

    private fun DesktopLineup.checkAbsent(original: String, second: String? = null) {
        assertTrue(ids().isEmpty())
        assertTrue(catalog.models.isEmpty())
        for (surface in ModelDiscovery.entries) {
            val discovery = DoorCatalog(this).discovery(surface = surface)
            assertTrue(discovery.getValue("data").jsonArray.isEmpty())
            assertTrue("4.7" !in discovery.toString())
        }
        for (id in listOfNotNull(original, second, grok.id, bare.id)) assertNull(find(id))
    }

    private fun door(
        providers: List<ServedProvider>,
        explicit: Map<String, String> = emptyMap(),
        unbuilt: Map<String, String> = emptyMap(),
        drifted: LineupDrift = LineupDrift { _, _ -> },
    ): DesktopProviders {
        val keys = providers.map { it.key } + unbuilt.keys
        return DesktopProviders(
            object : ServingProviders {
                override fun invoke(): List<ServedProvider> = providers
                override fun unbuilt(): Map<String, String> = unbuilt
            },
            ServingProviders { emptyList() },
            SelectorAliases(keys, explicit),
            PublishedCatalog(CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined),
            GatewayModelPolicySource {
                GatewayModelPolicy(providers = keys.associateWith { ProviderModelPolicy(ModelServeMode.ALL) })
            },
            drifted = drifted,
        )
    }

    @Test
    fun `a login that goes missing with no credential change leaves the published catalog once a read notices`() =
        runBlocking {
            val xai = provider("xai", grok)
            val republished = CompletableDeferred<Unit>()
            val lineups = republishing(listOf(xai), republished)
            val original = lineups.published().ids().single()
            xai.signedIn = false
            lineups.lineup()
            withTimeout(DRIFT_WAIT_MS) { republished.await() }
            lineups.lineup().checkAbsent(original)
        }

    @Test
    fun `a login that comes back with no credential change joins the published catalog once a read notices`() =
        runBlocking {
            val xai = provider("xai", grok).apply { signedIn = false }
            val republished = CompletableDeferred<Unit>()
            val lineups = republishing(listOf(xai), republished)
            lineups.published().checkAbsent("claude-xai--4.7")
            xai.signedIn = true
            lineups.lineup()
            withTimeout(DRIFT_WAIT_MS) { republished.await() }
            val back = lineups.lineup()
            assertEquals(setOf("claude-xai--4.7"), back.ids())
            back.checkRoute("claude-xai--4.7", "xai", grok.id, 128_000)
        }

    // A daemon republishes on its own scope when told of a drift (DaemonDesktop.drifted); this door does the same.
    private fun CoroutineScope.republishing(
        providers: List<ServedProvider>,
        republished: CompletableDeferred<Unit>,
    ): DesktopProviders {
        lateinit var lineups: DesktopProviders
        lineups = door(
            providers,
            drifted = LineupDrift { _, _ ->
                launch {
                    lineups.publish()
                    republished.complete(Unit)
                }
            },
        )
        return lineups
    }

    private suspend fun DesktopProviders.published(): DesktopLineup {
        publish()
        return lineup()
    }

    private fun DesktopLineup.ids(): Set<String> = DoorCatalog(this).desktopRead().map { it.id }.toSet()

    private fun DesktopLineup.checkRoute(
        selector: String,
        provider: String,
        model: String,
        window: Long,
        canonical: String = selector,
    ) {
        for (suffix in listOf("", "[500k]", "[1m]")) {
            val id = selector + suffix
            val ask = DoorAsk(buildJsonObject { put("model", id) }, id, session = "resume")
            val route = requireNotNull(DoorRouting().of(this, ask, null, named = true)) { "no route for $id" }
            assertEquals(provider, route.provider.key, id)
            assertEquals(model, route.upstream, id)
            assertEquals(canonical, route.canonicalId, id)
            assertEquals(window, route.provider.catalog.contextWindowFor(canonical + suffix), id)
        }
    }

    @Test
    fun `models discovered after daemon boot still get neutralized readable ids for Desktop`() {
        val bootRow = ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)
        val newRow = ModelEntry("gpt-6.3-astra", "GPT-6.3 Astra", contextWindow = 272_000, discovered = true)
        var liveModels = listOf(bootRow)
        val liveCatalog = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(bootRow),
            defaultContextWindow = 272_000,
            windows = CatalogWindows(
                liveWindows = LiveWindows {
                    ModelCatalog("claude-codex--", liveModels, defaultContextWindow = 272_000)
                },
            ),
        )
        // Touch boot-time names before gpt-6.3-astra exists (reproducing long-running daemon boot).
        assertEquals("claude-oai--6.2-sol", liveCatalog.names.nameOf("gpt-6.2-sol"))

        // Later refresh discovers gpt-6.3-astra.
        liveModels = listOf(bootRow, newRow)
        val provider = LiveNamingProvider("codex", liveCatalog)
        val rawLineup = DesktopLineup(
            providers = listOf(provider),
            models = listOf(
                DoorModel("claude-codex--gpt-6.2-sol", "GPT-6.2 Sol", "codex", "gpt-6.2-sol", discovered = true),
                DoorModel("claude-codex--gpt-6.3-astra", "GPT-6.3 Astra", "codex", "gpt-6.3-astra", discovered = true),
            ),
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf("codex")),
        )
        val published = PublishedCatalog(CatalogFile(tmp.resolve("model-catalog.json"), {}), Unconfined)
        runBlocking { published.publish(rawLineup) }
        val lineup = rawLineup.copy(catalog = published.current)
        val catalog = DoorCatalog(lineup)
        val desktopIds = catalog.discovery(surface = ModelDiscovery.DESKTOP).getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val settingsIds = catalog.inferenceModels(null)
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }

        assertTrue("claude-oai--6.3-astra" in desktopIds, "expected neutralized id in discovery: $desktopIds")
        assertTrue("claude-oai--6.3-astra" in settingsIds, "expected neutralized id in inferenceModels: $settingsIds")
        assertTrue(desktopIds.all(ClientModelNames::kept), "Desktop drops un-neutralized ids: $desktopIds")
        val ask = DoorAsk(
            buildJsonObject { put("model", "claude-oai--6.3-astra") },
            "claude-oai--6.3-astra",
            session = "s1",
        )
        assertEquals("gpt-6.3-astra", DoorRouting().of(lineup, ask, null, named = true)?.upstream)
    }
}

private fun provider(key: String, vararg entries: ModelEntry) =
    LiveNamingProvider(key, ModelCatalog("claude-$key--", entries.toList(), defaultContextWindow = 32_000))

private class LiveNamingProvider(
    override val key: String,
    override val catalog: ModelCatalog,
) : ServedProvider {
    override val usesLogin: Boolean = true
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = null
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 0
    override val requestReadTimeoutMs: Long = 0

    override fun quotaFull(): QuotaFull? = null

    var signedIn = true

    override suspend fun login(): ProviderLogin =
        if (signedIn) ProviderLogin.Ready else ProviderLogin.Missing("signed out")

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("naming test serves no turn")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("naming test counts no turn")
}

// How long a test waits for the republish a drift launched, so a door that never notices fails instead of hanging.
private const val DRIFT_WAIT_MS = 10_000L
