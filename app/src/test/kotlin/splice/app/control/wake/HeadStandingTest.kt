package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.app.control.FixturePorts
import splice.app.control.HeadAuthSurface
import splice.app.control.HeadSources
import splice.app.control.LiveBooks
import splice.app.control.ManagedHead
import splice.app.control.SessionPerfFacts
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.auth.HeadAccountPools
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaFull
import splice.core.usage.QuotaFullWindow
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.AccountQuotaSource
import splice.upstream.credentials.PoolAccount
import splice.upstream.credentials.Selection
import splice.upstream.retry.RateLimitCooldown
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

class HeadStandingTest {
    private val spent = HeadAccountView(
        "spent",
        primary = true,
        selected = true,
        available = true,
        plan = null,
        quota = HeadAccountQuota(readsFull = QuotaFull(QuotaFullWindow.FIVE_HOUR, 9_000)),
    )
    private val free = HeadAccountView("free", primary = false, selected = false, available = true, plan = null)

    /** What the pool says of a login its organization blocked, once the hold for that refusal has run out. */
    private val blocked = free.copy(
        label = "blocked",
        credential = HeadAccountCredential(
            ownerBlock = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "its organization's settings"),
        ),
    )

    private fun standing(vararg logins: HeadAccountView, stop: LimitStop? = null): HeadStanding =
        standing(HeadAccountPoolSource { HeadAccountPoolView(null, logins.toList(), null) }, stop)

    private fun standing(pool: HeadAccountPoolSource, stop: LimitStop? = null): HeadStanding {
        val session = StoppedSession(WakeRig.session("a"), WakeRig.limit(null), ConversationEnd(stop, null))
        val heads = mapOf(HEAD to managed(pool))
        return SessionPerfFacts(heads, LiveBooks(heads, FixturePorts()), FixturePorts()).standing(session)
    }

    @Test
    fun `a login its organization blocked cannot take a session over, though the pool reads it as available`() {
        assertEquals(HeadStanding.HELD, standing(spent, blocked))
        assertEquals(HeadStanding.SERVES, standing(spent, blocked, free))
    }

    @Test
    fun `spent, unavailable and absent logins do not serve, and a head without a pool cannot say`() {
        assertEquals(HeadStanding.HELD, standing(spent, free.copy(available = false)))
        assertEquals(HeadStanding.SERVES, standing(free.copy(quota = HeadAccountQuota(holds = HeadAccountHolds()))))
        assertEquals(HeadStanding.UNKNOWN, standing())
    }

    @Test
    fun `a login refused at its last sign-in cannot take a session over until it has worked again`() {
        var now = 1_000_000L
        val pool = AccountPool(listOf(login("one", primary = true)), WallClock { now })
        val source = requireNotNull(HeadAccountPools().source(pool))
        val refused = pool.select("other") as Selection.Chosen
        refused.account.markCredentialUnavailable(null)

        now += 3 * 3_600_000L
        assertTrue(source.view(null).accounts.single().available, "its hold has run out, so a turn may ask it")
        assertEquals(HeadStanding.HELD, standing(source))

        (pool.select("other") as Selection.Chosen).account.markTurnSucceeded()
        assertEquals(HeadStanding.SERVES, standing(source))
    }

    @Test
    fun `a stop that only the conversation shows is held by its own model's week`() {
        val week = PlanLimit("seven_day_made_up", resetEpochSeconds = 9_000, model = "made-up")
        val login = free.copy(quota = HeadAccountQuota(holds = HeadAccountHolds(models = listOf(week))))
        assertEquals(HeadStanding.HELD, standing(login, stop = WakeRig.stop().copy(model = "made-up")))
        assertEquals(HeadStanding.SERVES, standing(login, stop = WakeRig.stop().copy(model = "another")))
    }

    private fun login(label: String, primary: Boolean) = PoolAccount(
        label = label,
        primary = primary,
        auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = Credentials.Bearer("made-up")
            override suspend fun refresh(): Credentials = credentials()
            override suspend fun describe() = AuthDescription(true, HEAD)
        },
        quota = AccountQuotaSource { null },
        cooldown = RateLimitCooldown(ElapsedClock { 0L }),
    )

    private fun managed(pool: HeadAccountPoolSource): ManagedHead = ManagedHead(
        head = object : Head {
            override val key = HEAD
            override val label = HEAD
            override val port = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot() = HeadHealth(true, true, 0, HEAD)
        },
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(true, HEAD, emptyMap())
        },
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, null) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = ""
            },
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        authSurface = HeadAuthSurface(accountPool = pool),
    )
}
