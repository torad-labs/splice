package splice.upstream.retry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.upstream.RetryNotice
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

private const val SIX_DAYS_S = 6L * 24 * 3_600
private const val MS = 1_000L
private val BOOT = Instant.parse("2026-09-29T01:15:00Z").toEpochMilli()

/** V4-412: a provider's word about when it stops refusing survives the restart the operator does on
 *  every green jar. A cooldown rebuilt from the same file (a fresh elapsed clock, as after a restart)
 *  still reports the provider's reset and the plan window, so status reads out of quota with no turn
 *  in between; what gates turns (the horizon) is not stored, so the first turn still probes upstream. */
class ProviderHoldRestartTest {
    private val wall = BOOT
    private val logs = mutableListOf<String>()

    private fun boot(dir: Path, wallMs: Long = wall) = RateLimitCooldown(
        clock = ElapsedClock { 0L },
        wallClock = WallClock { wallMs },
        store = FileProviderHoldStore(dir.resolve("hold.json"), LogSink { logs += it }),
    )

    /** A weekly limit whose reset the reply's reader read from its body ("resets_at", the ChatGPT backend). */
    private fun weeklyLift(resetAt: Long): Lift = Lift.At(Instant.ofEpochSecond(resetAt), firm = true, LiftSource.BODY)

    /** The limit a turn ended on, as the post's ending records it on the login (RetryEndings). */
    private fun RateLimitCooldown.refused(lift: Lift) = limitLeft(
        LimitLeft(lift = lift, pushbackMs = null, planLimit = null, pooled = false),
        RetryNotice {},
    )

    @Test
    fun `the provider reset survives a restart and reads out of quota with no turn`(@TempDir dir: Path) {
        val resetAt = wall / MS + SIX_DAYS_S
        boot(dir).refused(weeklyLift(resetAt))

        val restarted = boot(dir)

        assertEquals(resetAt * MS - wall, restarted.providerUnavailableForMs())
        assertEquals(0L, restarted.remainingMs(), "the gating horizon is not stored: the first turn probes")
    }

    @Test
    fun `the plan hold survives a restart and the restart's clear`(@TempDir dir: Path) {
        val limit = PlanLimit("seven_day", wall / MS + SIX_DAYS_S)
        boot(dir).planHold.hold(limit, RetryNotice {})

        val restarted = boot(dir)
        restarted.clear()
        restarted.clearUnavailable()

        assertEquals(limit, restarted.planHold.live())
        assertEquals(limit.resetEpochSeconds * MS - wall, restarted.planHold.forMs())
    }

    @Test
    fun `a pooled account's selection cooldown clears on restart but its provider reset does not`(@TempDir dir: Path) {
        boot(dir).markUnavailable(SIX_DAYS_S * MS)

        val restarted = boot(dir)
        restarted.clearUnavailable()

        assertEquals(SIX_DAYS_S * MS, restarted.providerUnavailableForMs())
        assertEquals(0L, restarted.unavailableForMs())
    }

    @Test
    fun `a pooled retry hint excludes locally without creating or replacing a persisted reset`(@TempDir dir: Path) {
        val delay = 61_000_000L
        val hint = Lift.At(Instant.ofEpochMilli(wall + delay), true, LiftSource.RETRY_AFTER)
        val left = LimitLeft(hint, delay, planLimit = null, pooled = true)
        val first = boot(dir)

        first.limitLeft(left, RetryNotice {})
        assertEquals(120_000L, first.unavailableForMs())
        assertEquals(0L, boot(dir).providerUnavailableForMs())

        first.refused(weeklyLift(wall / MS + SIX_DAYS_S))
        first.limitLeft(left, RetryNotice {})
        val restored = boot(dir)
        assertEquals(SIX_DAYS_S * MS, restored.providerUnavailableForMs())
        assertEquals(0L, restored.unavailableForMs())
    }

    @Test
    fun `holds whose instant has passed load as none and leave no file`(@TempDir dir: Path) {
        val resetAt = wall / MS + 600
        val first = boot(dir)
        first.refused(weeklyLift(resetAt))
        first.planHold.hold(PlanLimit("seven_day", resetAt), RetryNotice {})

        val later = boot(dir, wallMs = (resetAt + 1) * MS)

        assertEquals(0L, later.providerUnavailableForMs())
        assertNull(later.planHold.live())
        assertFalse(Files.exists(dir.resolve("hold.json")), "a passed statement is not kept")
    }

    @Test
    fun `a corrupt file loads as none with one diagnostic that leaks nothing, a missing one says nothing`(
        @TempDir dir: Path,
    ) {
        boot(dir)
        assertTrue(logs.isEmpty(), "a first boot has no file and no diagnostic: $logs")
        Files.writeString(dir.resolve("hold.json"), """{"reset_at_epoch_seconds": SECRET-not-json""")

        val restarted = boot(dir)

        assertEquals(0L, restarted.providerUnavailableForMs())
        assertNull(restarted.planHold.live())
        assertEquals(1, logs.size, logs.toString())
        assertFalse(logs.single().contains("SECRET"), "the diagnostic names the path, never the content")
    }

    @Test
    fun `an earlier posting cannot erase newer persisted provider facts`(@TempDir dir: Path) {
        val first = boot(dir)
        val accepted = first.acceptance()
        val resetAt = wall / MS + SIX_DAYS_S
        val plan = PlanLimit("seven_day", resetAt)
        first.refused(weeklyLift(resetAt))
        first.planHold.hold(plan, RetryNotice { })

        accepted()

        assertTrue(Files.exists(dir.resolve("hold.json")))
        val restarted = boot(dir)
        assertEquals(resetAt * MS - wall, restarted.providerUnavailableForMs())
        assertEquals(plan, restarted.planHold.live())

        aReadingUnderWayKeepsANewerRefusal(dir.resolve("reading"))
    }

    /** A usage reading weighed while a refusal is being written waits for it: the refusal's monitor is held here, the
     *  refusal is recorded once the reading waits on it, and a restart finds both windows. */
    private fun aReadingUnderWayKeepsANewerRefusal(dir: Path) {
        val resetAt = wall / MS + SIX_DAYS_S
        val login = PlanLimit("five_hour", resetAt)
        val opus = PlanLimit("seven_day_opus", resetAt, model = "claude-opus-5")
        val holds = ProviderHolds(FileProviderHoldStore(dir.resolve("hold.json"), LogSink { logs += it }))
        val planHold = PlanHold(ElapsedClock { 0L }, WallClock { wall }, holds)
        planHold.hold(login, RetryNotice { })
        val full = QuotaSnapshot(fiveHour = QuotaWindow(usedPercent = 100.0, resetsAt = resetAt, windowSeconds = null))
        val reading = Thread { planHold.weigh(full) }

        synchronized(holds) {
            reading.start()
            while (reading.isAlive && reading.state != Thread.State.BLOCKED) Thread.onSpinWait()
            assertEquals(Thread.State.BLOCKED, reading.state, "the reading waits for the refusal being written")
            planHold.hold(opus, RetryNotice { })
        }
        reading.join()

        val restarted = boot(dir)
        assertEquals(login, restarted.planHold.live())
        assertEquals(listOf(opus), restarted.planHold.models(), "the refusal the reading had not seen is kept")
    }

    @Test
    fun `an answered turn on a head with nothing held writes nothing`(@TempDir dir: Path) {
        boot(dir).acceptance()()

        assertFalse(Files.exists(dir.resolve("hold.json")))
        assertTrue(logs.isEmpty(), logs.toString())
    }
}
