// NEW: gateway-no-heads. One persisted identity has one set of books, however many routes serve it: a legacy head and
// the gateway's runtime for the same provider share the stores, the account pool and the quota pollers, and two
// identities never do, whatever their names. A second store over one file would serve each route a stale copy of the
// other's hours.
package splice.app.head

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.accounts.order.HeadAccountOrderSource
import splice.accounts.pool.HeadAccountAskSource
import splice.accounts.pool.HeadAccountPinSource
import splice.accounts.pool.HeadAccountPoolSource
import splice.app.head.books.StartQuotaPoller
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.topology.AuthKind
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.usage.SEVEN_DAY_CLAIM
import splice.core.util.ElapsedClock
import splice.head.usage.QuotaTracker
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import splice.oauth.OAuthAccountFiles
import splice.storage.config.StatePaths
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.Selection
import splice.usage.quota.QuotaCadence
import splice.usage.quota.QuotaClocks
import splice.usage.quota.QuotaPoller
import splice.usage.quota.QuotaProbe
import splice.usage.quota.QuotaSnapshotSink
import java.nio.file.Files
import java.nio.file.Path

class ManagedHeadFactoryBooksTest {
    @Test
    fun `a same-key head shows the gateway's usage and quota`(@TempDir tmp: Path) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("same"))
        val rig = ManagedHeadRig(statePaths, backgroundScope)
        val ctx = ManagedHeadBuilds.codex(statePaths, key = "codex")
        val managed = rig.factory.assembleHead(ctx, controlPort = 3098)
        val route = rig.factory.assembleRoute(rig.gatewayFor(ctx), layer = "providers.codex")

        route.books.stores.usageStore.appendOutputTokens(123L)
        val reset = System.currentTimeMillis() / 1_000L + 3_600L
        route.books.quota.primary.record(QuotaSnapshot(null, QuotaWindow(73.0, reset, 604_800L), "plus"))

        val usage = managed.sources.usage.snapshot()
        assertEquals(123L, usage.outputTokens5h)
        assertEquals(73, usage.quota?.sevenDay?.usedPct)
    }

    @Test
    fun `a key asked for under another provider is refused, never answered with the first provider's books`(
        @TempDir tmp: Path,
    ) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("other"))
        val rig = ManagedHeadRig(statePaths, backgroundScope)
        val ctx = ManagedHeadBuilds.codex(statePaths, key = "codex")
        rig.factory.assembleHead(ctx, controlPort = 3098)
        val unrelated = ctx.copy(head = ctx.listener.copy(provider = "openrouter"))

        val refused = assertThrows<IllegalStateException> {
            rig.factory.booksOf(unrelated, rig.assembly.buildProvider(unrelated))
        }

        assertTrue("codex" in refused.message.orEmpty() && "openrouter" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a legacy head and the gateway runtime over the same accounts share pool, quotas, holds and pollers`(
        @TempDir tmp: Path,
    ) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("shared-codex"))
        val authFile = statePaths.stateDir.resolve("auth.json")
        Files.createDirectories(statePaths.stateDir)
        Files.writeString(authFile, "{}")
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, authFile, "backup", buildJsonObject {})

        // One poller per account, each reading a figure of its own, so a tracker filled by the wrong one shows.
        val started = mutableListOf<QuotaTracker>()
        val probedAt = System.currentTimeMillis()
        val pollers = StartQuotaPoller { head, _, tracker, intervalMs ->
            started += tracker
            val usedPercent = 10.0 * started.size
            QuotaPoller(
                backgroundScope,
                head,
                QuotaProbe {
                    val window = QuotaWindow(usedPercent, probedAt / 1_000L + 3_600L, 604_800L)
                    QuotaSnapshot(sevenDay = window, plan = "plus", updatedAt = probedAt)
                },
                QuotaSnapshotSink(tracker::record),
                { },
                cadence = QuotaCadence(intervalMs = intervalMs),
                clocks = QuotaClocks(elapsed = ElapsedClock { 0L }),
            )
        }
        val rig = ManagedHeadRig(statePaths, backgroundScope, startQuotaPoller = pollers)
        val headCtx = ManagedHeadBuilds.codex(statePaths, key = "claudex", quotaPoll = "auto")
        val routeCtx = rig.gatewayFor(headCtx)

        val managed = rig.factory.assembleHead(headCtx, controlPort = 3098)
        val route = rig.factory.assembleRoute(routeCtx, layer = "providers.codex")
        val headBooks = rig.factory.booksOf(headCtx, rig.assembly.buildProvider(headCtx))

        route.books.stores.usageStore.appendOutputTokens(123L)
        assertEquals(123L, route.books.stores.usageStore.readState().outputTokens5h)
        assertEquals(0L, headBooks.stores.usageStore.readState().outputTokens5h, "usage stores stay per key")

        val headPoolSource = requireNotNull(managed.authSurface.accountPool)
        val routePool = requireNotNull(route.books.stores.accounts.pool)
        val quotas = route.books.stores.accounts.quotas
        assertEquals(setOf("primary", "backup"), quotas.keys)
        assertEquals(2, started.size, "each account is polled once, however many routes serve it")
        assertEquals(quotas.values.toSet(), started.toSet(), "the pollers fill the trackers the books hold")
        managed.sources.usage.probeNow()
        val headUsed = headPoolSource.view(null).accounts.associate { it.label to it.quota.sevenDay.usedPercent }
        assertEquals(setOf(10.0, 20.0), headUsed.values.toSet(), "one probe reads every account")
        assertEquals(headUsed, quotas.mapValues { (_, tracker) -> tracker.snapshot()?.sevenDay?.usedPercent })

        val nowMs = System.currentTimeMillis()
        quotas.getValue("primary").record(
            QuotaSnapshot(null, QuotaWindow(73.0, nowMs / 1_000L + 3_600L, 604_800L), "plus", nowMs),
        )
        val primaryView = headPoolSource.view(null).accounts.single { it.label == "primary" }
        assertEquals(73.0, primaryView.quota.sevenDay.usedPercent, "quota recorded on gateway shows on head view")

        val orderSource = headPoolSource as HeadAccountOrderSource
        assertTrue(orderSource.setOrder(listOf("backup", "primary")))
        assertEquals(listOf("backup", "primary"), routePool.order)

        assertSharedPoolSync(headPoolSource, routePool, label = "backup", where = "chatgpt.com")
    }

    @Test
    fun `a claude head and the gateway anthropic runtime share the added-account pool without colliding holds`(
        @TempDir tmp: Path,
    ) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("shared-claude"))
        ManagedHeadBuilds.seedClaudeAccount(statePaths, head = "claude", label = "acct-a")
        ManagedHeadBuilds.seedClaudeAccount(statePaths, head = "claude", label = "acct-b")

        val declared = DeclaredHeads { mapOf("claude" to DeclaredHead("anthropic", emptyList())) }
        val rig = ManagedHeadRig(statePaths, backgroundScope, declared = declared)
        val headCtx = ManagedHeadBuilds.claude(statePaths, key = "claude")
        val routeCtx = rig.gatewayFor(headCtx)

        val managed = rig.factory.assembleHead(headCtx, controlPort = 3098)
        val route = rig.factory.assembleRoute(routeCtx, layer = "providers.anthropic")
        val headBooks = rig.factory.booksOf(headCtx, rig.assembly.buildProvider(headCtx))

        route.books.stores.usageStore.appendOutputTokens(456L)
        assertEquals(456L, route.books.stores.usageStore.readState().outputTokens5h)
        assertEquals(0L, headBooks.stores.usageStore.readState().outputTokens5h, "usage stores stay per key")

        val headPoolSource = requireNotNull(managed.authSurface.accountPool)
        val routePool = requireNotNull(route.books.stores.accounts.pool)
        val nowMs = System.currentTimeMillis()
        route.books.stores.accounts.quotas.getValue("acct-a").record(
            QuotaSnapshot(null, QuotaWindow(64.0, nowMs / 1_000L + 3_600L, 604_800L), "pro", nowMs),
        )
        val acctAView = headPoolSource.view(null).accounts.single { it.label == "acct-a" }
        assertEquals(64.0, acctAView.quota.sevenDay.usedPercent, "quota recorded on gateway shows on head view")

        assertSharedPoolSync(
            headPoolSource,
            routePool,
            label = "acct-b",
            where = "claude.ai",
            excludedForRoute = setOf("claude-code"),
        )
        assertFalse(
            Files.exists(statePaths.stateDir.resolve("anthropic%acct-b-provider-hold.json")),
            "second route must not create duplicate provider hold files under its own key",
        )
    }

    private fun assertSharedPoolSync(
        headPoolSource: HeadAccountPoolSource,
        routePool: AccountPool,
        label: String,
        where: String,
        excludedForRoute: Set<String> = emptySet(),
    ) {
        val pinSource = headPoolSource as HeadAccountPinSource
        assertTrue(pinSource.pin(label, null))
        assertEquals(label, routePool.pinned(null))
        assertEquals(label, routePool.nextTargetLabel())

        val chosen = routePool.select("sess-door", excluded = excludedForRoute) as Selection.Chosen
        assertEquals(label, chosen.account.account.label)
        val block = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, where)
        chosen.account.markCredentialUnavailable(block)

        val blockedView = headPoolSource.view(null).accounts.single { it.label == label }
        assertFalse(blockedView.available, "blocked account must read unavailable on /api/accounts")
        assertEquals(block, blockedView.credential.ownerBlock)
        assertNotNull(blockedView.credential.excludedUntilEpochMillis)

        val resetEpochSeconds = System.currentTimeMillis() / 1_000L + 3_600L
        chosen.account.account.cooldown.planHold.hold(PlanLimit(SEVEN_DAY_CLAIM, resetEpochSeconds)) {}
        val hold = headPoolSource.view(null).accounts.single { it.label == label }.quota.holds.wholeLogin
        assertEquals(resetEpochSeconds, hold?.resetEpochSeconds)

        val askSource = headPoolSource as HeadAccountAskSource
        assertTrue(askSource.askAgain(label))
        val afterAsk = routePool.view(null).accounts.single { it.label == label }
        assertEquals(null, afterAsk.credential.excludedUntilEpochMillis)
    }

    @Test
    fun `two routes pointing at different credential files do not share a pool`(@TempDir tmp: Path) = runTest {
        val statePaths = StatePaths(baseOverride = tmp.resolve("distinct-creds"))
        val authA = statePaths.stateDir.resolve("auth-a.json")
        val authB = statePaths.stateDir.resolve("auth-b.json")
        Files.createDirectories(statePaths.stateDir)
        Files.writeString(authA, "{}")
        Files.writeString(authB, "{}")
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, authA, "backup", buildJsonObject {})
        OAuthAccountFiles().writeLabeled(AuthKind.ChatgptOAuth, authB, "backup", buildJsonObject {})

        val rig = ManagedHeadRig(statePaths, backgroundScope)
        val first = ManagedHeadBuilds.codex(statePaths, key = "claudex-a", authFile = authA)
        val second = ManagedHeadBuilds.codex(statePaths, key = "claudex-b", authFile = authB)

        val headA = rig.factory.assembleHead(first, controlPort = 3098)
        val headB = rig.factory.assembleHead(second, controlPort = 3100)
        val a = rig.factory.booksOf(first, rig.assembly.buildProvider(first))
        val b = rig.factory.booksOf(second, rig.assembly.buildProvider(second))

        val pinA = requireNotNull(headA.authSurface.accountPool) as HeadAccountPinSource
        assertTrue(pinA.pin("backup", null))
        assertEquals(null, b.stores.accounts.pool?.pinned(null), "pin on first file does not affect second")
        val nowMs = System.currentTimeMillis()
        a.stores.accounts.quotas.getValue("primary").record(
            QuotaSnapshot(null, QuotaWindow(81.0, nowMs / 1_000L + 3_600L, 604_800L), "plus", nowMs),
        )
        val bPrimary =
            requireNotNull(headB.authSurface.accountPool).view(null).accounts.single { it.label == "primary" }
        assertEquals(null, bPrimary.quota.sevenDay.usedPercent, "quota on first file does not leak to second")
    }
}
