package splice.upstream.credentials

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.usage.PlanLimit
import splice.core.usage.SEVEN_DAY_CLAIM
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.retry.RateLimitCooldown

private const val THIRTY_SECONDS_MS = 30_000L
private const val NINETY_SECONDS_MS = 90_000L

class AccountPoolProviderResetTest {
    @Test
    fun `a plan reset stays exact when the elapsed read crosses the pool snapshot second`() {
        val fixture = AccountPoolTest.Fixture()
        fixture.now.set(1_000_999L)
        var elapsed = 0L
        val cooldown = RateLimitCooldown(ElapsedClock { elapsed }, WallClock(fixture.now::get))
        val primary = fixture.account("primary", primary = true).copy(cooldown = cooldown)
        val pool = fixture.pool(primary)
        val refusal = PlanLimit(SEVEN_DAY_CLAIM, 1_030L)
        cooldown.planHold.hold(refusal) {}

        // The pool already sampled its wall clock when the elapsed clock ticked over.
        elapsed += 1L
        assertEquals(refusal.resetEpochSeconds, pool.view(null).blockedUntilEpochSecondsByLabel["primary"])
        cooldown.markUnavailable(NINETY_SECONDS_MS)
        assertEquals(1_090L, pool.view(null).blockedUntilEpochSecondsByLabel["primary"])
    }

    @Test
    fun `a pool with every account cooling reads the earliest provider reset`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        primary.cooldown.markUnavailable(NINETY_SECONDS_MS)
        backup.cooldown.markUnavailable(THIRTY_SECONDS_MS)

        assertEquals(THIRTY_SECONDS_MS, pool.providerResetForMs)
    }

    @Test
    fun `a pool with any account free to try has no head-wide reset`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        primary.cooldown.markUnavailable(NINETY_SECONDS_MS)

        assertEquals(0L, pool.providerResetForMs)
    }

    @Test
    fun `a pool reads ready again once the cooling accounts recover`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary)
        primary.cooldown.markUnavailable(THIRTY_SECONDS_MS)
        fixture.advanceElapsed(NINETY_SECONDS_MS)

        assertEquals(0L, pool.providerResetForMs)
    }
}
