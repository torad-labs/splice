package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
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
import splice.app.control.ManagedHead
import splice.app.control.SessionPerfFacts
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.usage.QuotaFull
import splice.core.usage.QuotaFullWindow
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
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

    private fun standing(vararg logins: HeadAccountView): HeadStanding {
        val pool = HeadAccountPoolSource { HeadAccountPoolView(null, logins.toList(), null) }
        return SessionPerfFacts(mapOf(HEAD to managed(pool)), FixturePorts()).standing("a", WakeRig.limit(null))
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
