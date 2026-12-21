// NEW: v0.4.0 FEATURES.md §11 — NEVER-BELOW-STATUS-QUO for the account pool: a head holding one
// account assembles exactly as before 0.4.0 (no pool, no account projection), and the primary's
// quota snapshot keeps living in the per-head state file an upgraded install already has.
package splice.app.head

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityStatus
import splice.app.TokenUrlRefreshCall
import splice.app.desktop.DaemonDesktop
import splice.app.head.books.QuotaPollSeams
import splice.app.head.books.StartQuotaPoller
import splice.app.models.PoolCatalogRosters
import splice.app.provider.HeadBuildInputs
import splice.app.provider.ModelRosters
import splice.app.provider.ProviderAssembly
import splice.app.provider.ProviderBuild
import splice.app.provider.ProviderLogins
import splice.app.provider.ServedTarget
import splice.app.provider.ServingProviders
import splice.app.provider.UpstreamFaultPlan
import splice.auth.EndpointModels
import splice.auth.SignInPlanner
import splice.client.desktop.DesktopAppConfig
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.turn.WatchdogBudget
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.usage.SEVEN_DAY_CLAIM
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.DoorAsk
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.testing.DoorRoutingFixture
import splice.head.usage.QuotaTracker
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ModelServeMode
import splice.models.catalog.ProviderModelPolicy
import splice.oauth.OAuthAccountFiles
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.credentials.Selection
import splice.upstream.retry.RateLimitCooldown
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val HEAD = "claudex"
private const val USED_PCT = 42

class ManagedHeadFactoryAccountsTest {

    @Test
    fun `a head holding only its primary account gets no pool and no account projection`(@TempDir tmp: Path) =
        runTest {
            val statePaths = StatePaths(baseOverride = tmp.resolve("single"))
            val managed = factory(statePaths, backgroundScope).assembleHead(build(statePaths), controlPort = 3098)
            assertNull(managed.authSurface.accountPool, "one account is no choice: the pre-0.4.0 path end to end")
            assertNull(managed.authSurface.accountAuth)
        }

    @Test
    fun `a second labeled account makes a pool`(@TempDir tmp: Path) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("pool"))
        val ctx = build(statePaths)
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, primaryFile(ctx), "backup", buildJsonObject {})
        val managed = factory(statePaths, backgroundScope).assembleHead(ctx, controlPort = 3098)
        val labels = checkNotNull(managed.authSurface.accountPool).view(null).accounts.map { it.label }
        assertEquals(listOf("primary", "backup"), labels)
    }

    @Test
    fun `the primary's quota stays in the per-head state file an upgraded install already has`(
        @TempDir tmp: Path,
    ) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("upgrade"))
        val ctx = build(statePaths)
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, primaryFile(ctx), "backup", buildJsonObject {})
        val resetsAt = System.currentTimeMillis() / 1_000L + 3_600L
        QuotaTracker(statePaths.quotaFile(HEAD)).record(
            QuotaSnapshot(fiveHour = QuotaWindow(USED_PCT.toDouble(), resetsAt, 18_000L)),
        )

        val managed = factory(statePaths, backgroundScope).assembleHead(ctx, controlPort = 3098)

        assertEquals(USED_PCT, managed.sources.usage.snapshot().quota?.fiveHour?.usedPct, "the head's tracked quota")
        val primary = checkNotNull(managed.authSurface.accountPool).view(null).accounts.first { it.primary }
        assertEquals(USED_PCT.toDouble(), primary.quota.fiveHour.usedPercent, "the pool's primary reads the same file")
    }

    @Test
    fun `Astra availability follows the gateway credential from open through refusal and acceptance`(
        @TempDir tmp: Path,
    ) = runTest {
        val env = EnvReader { if (it == "HOME") tmp.toString() else null }
        val paths = StatePaths(baseOverride = tmp.resolve("gateway"), homeDir = tmp, envReader = env)
        val ctx = build(paths, key = "codex", modelId = "gpt-6.2-astra")
        val authFile = primaryFile(ctx)
        seed(authFile)
        val factory = factory(paths, backgroundScope)
        val route = factory.assembleRoute(ctx, "providers.codex")
        val managed = factory.managed(ctx, route.prepared, route.runtime.head, launchSpec = null)
        val target = ServedTarget(managed, "providers.codex")
        val served = ServedProviderRoute("codex", ctx, route, ProviderLogins(), target)
        val pool = requireNotNull(route.books.stores.accounts.pool)
        val at = System.currentTimeMillis()
        val reset = at / 1000 + 3600
        route.books.quota.accounts.values.forEach {
            it.record(QuotaSnapshot(sevenDay = QuotaWindow(100.0, reset, 604800), updatedAt = at))
        }
        val (primary, backup) = pool.members
        val refusal = PlanLimit(SEVEN_DAY_CLAIM, reset)
        primary.cooldown.planHold.hold(refusal) {}
        val desktop = gateway(paths, env, served)
        val selector = "claude-codex--gpt-6.2-astra"
        val ask = DoorAsk(buildJsonObject { put("model", selector) }, selector, "session")
        val routed = requireNotNull(DoorRoutingFixture().of(requireNotNull(desktop.opened).lineup(), ask, null, true))
        assertEquals("codex", routed.provider.key)
        assertEquals("gpt-6.2-astra", routed.upstream)
        val selection = pool.select("session", emptySet(), callerCredentialKey = null, model = routed.upstream)
            as Selection.Chosen
        assertEquals(backup.label, selection.account.account.label)

        // An old config that still declares a head must not duplicate or distort the provider's row.
        val oldConfig = mapOf(HEAD to factory.assembleHead(build(paths), controlPort = 3098))
        for (heads in listOf(oldConfig, emptyMap())) {
            GatewayAccountsHttp(paths, heads, desktop).use { http ->
                http.start()
                http.assertRoster()
                assertRefusalCycle(http, backup.cooldown, refusal, requireNotNull(routed.canonicalId), routed.upstream)
                if (heads.isNotEmpty()) return@use
                desktop.modelPolicies.update {
                    val hidden = ProviderModelPolicy(ModelServeMode.CUSTOM, emptyList())
                    GatewayModelPolicy(providers = mapOf("codex" to hidden))
                }
                assertEquals(emptyList<String>(), http.report().availableModels)
                Files.writeString(authFile, "{}")
                val signedOut = http.report()
                assertEquals(AvailabilityStatus.UNAUTHENTICATED, signedOut.providers.single().status)
                assertEquals(emptyList<String>(), signedOut.availableModels)
            }
        }
    }

    private fun seed(authFile: Path) {
        Files.createDirectories(authFile.parent)
        fun login(label: String) = buildJsonObject {
            put(
                "tokens",
                buildJsonObject {
                    put("access_token", "test-$label")
                    put("account_id", label)
                },
            )
        }
        Files.writeString(authFile, login("primary").toString())
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, authFile, "backup", login("backup"))
    }

    private suspend fun gateway(paths: StatePaths, env: EnvReader, served: ServedProviderRoute): DaemonDesktop {
        val desktop = DaemonDesktop(
            Topology(),
            paths,
            log = {},
            library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList()),
        )
        desktop.open(
            ServingProviders { listOf(served) },
            ServingProviders { emptyList() },
            3096,
            ModelRosters(paths, LogSink {}, EndpointModels(env)),
            PoolCatalogRosters(emptyMap()) { null },
        )
        return desktop
    }

    private fun assertRefusalCycle(
        http: GatewayAccountsHttp,
        cooldown: RateLimitCooldown,
        refusal: PlanLimit,
        selector: String,
        upstream: String,
    ) {
        val before = http.report()
        assertEquals(listOf("codex"), before.providers.map { it.provider })
        assertEquals(AccountCounts(1, 2), before.providers.single().counts)
        val openLogin = before.providers.single().accounts.single { it.available }
        assertEquals(100.0, openLogin.details.usage.sevenDayUsedPercent)
        assertEquals(listOf(selector), before.availableModels)

        cooldown.planHold.hold(refusal) {}
        val held = http.report()
        assertEquals(AccountCounts(0, 2), held.providers.single().counts)
        assertEquals(AvailabilityStatus.EXHAUSTED, held.unavailableProviders.single().status)
        assertEquals(refusal.resetEpochSeconds, held.unavailableProviders.single().earliestResetEpochSeconds)
        assertEquals(emptyList<String>(), held.availableModels)

        cooldown.acceptance(upstream).invoke()
        assertEquals(before, http.report())
    }

    private fun primaryFile(ctx: ProviderBuild): Path = Path.of(checkNotNull(ctx.providerCfg.auth.file))

    private fun factory(statePaths: StatePaths, scope: CoroutineScope): ManagedHeadFactory {
        val log = LogSink { }
        val config = ConfigService(statePaths)
        val mgmtKey = MgmtKey(statePaths)
        val signInPlanner = SignInPlanner()
        return ManagedHeadFactory(
            statePaths = statePaths,
            providerAssembly = ProviderAssembly(
                statePaths,
                scope,
                log,
                TokenUrlRefreshCall { _, _ -> error("refresh must not run during assembly") },
            ),
            serving = HeadServing(HeadServerFactory(config, mgmtKey, log)),
            launchSpecFactory = LaunchSpecFactory(
                topology = Topology(),
                signInPlanner = signInPlanner,
                mgmtKey = mgmtKey,
                buildInputs = HeadBuildInputs(config, signInPlanner),
            ),
            log = log,
            quotaSeams = QuotaPollSeams(
                scope,
                log,
                startQuotaPoller = StartQuotaPoller { _, _, _, _ -> null },
            ),
        )
    }

    private fun build(statePaths: StatePaths, key: String = HEAD, modelId: String = "gpt-5.6-sol"): ProviderBuild {
        val model = ModelEntry(id = modelId, contextWindow = 400_000)
        return ProviderBuild(
            key = key,
            head = HeadConfig(
                provider = "codex",
                port = 3099,
                discoveryPrefix = "claude-codex--",
                pinnedModel = model.id,
                claude = ClaudeWrapperConfig(command = HEAD, configDir = statePaths.stateDir.toString()),
            ),
            providerCfg = ProviderConfig(
                dialect = Dialect.OPENAI_RESPONSES,
                baseUrl = "https://chatgpt.com/backend-api/codex",
                auth = AuthConfig(kind = "chatgpt-oauth", file = statePaths.stateDir.resolve("auth.json").toString()),
            ),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                models = listOf(model),
                defaultContextWindow = model.contextWindow,
            ),
            faultPlan = UpstreamFaultPlan(
                watchdog = WatchdogBudget(300.seconds, 300.seconds, 900.seconds),
                loginCommand = "claudex login",
            ),
            cfg = ConfigService(statePaths, headOverrides = mapOf("quotaPoll" to "off")).getConfig(),
        )
    }

    @Test
    fun `gateway accounts roster exposes pinned label from shared pool`(@TempDir tmp: Path) = runTest {
        val env = EnvReader { if (it == "HOME") tmp.toString() else null }
        val paths = StatePaths(baseOverride = tmp.resolve("pin"), homeDir = tmp, envReader = env)
        val ctx = build(paths, key = "codex")
        seed(primaryFile(ctx))
        val factory = factory(paths, backgroundScope)
        val route = factory.assembleRoute(ctx, "providers.codex")
        val pool = requireNotNull(route.books.stores.accounts.pool)
        assertEquals(true, pool.pin("backup"))
        val pinned = GatewayAccounts.of("codex", route, nowSeconds = 1_700_000_000L)
        assertEquals("backup", pinned.pool.pinnedLabel)
        pool.unpin()
        val unpinned = GatewayAccounts.of("codex", route, nowSeconds = 1_700_000_000L)
        assertEquals(null, unpinned.pool.pinnedLabel)
    }
}
