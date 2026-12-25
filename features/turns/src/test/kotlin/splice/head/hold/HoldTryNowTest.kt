// NEW: the console's try-now while an earlier turn of the login is sending. It asked only the turn held longest, so a
// probe still waiting for its answer, or a turn that had moved on to another login, made the console answer that no
// turn was held while others waited beside it.
package splice.head.hold

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LimitWindow
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.util.WallClock
import splice.upstream.Waiter
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.Probes
import java.time.Instant

/** Where the wall clock starts: Oct 26, 2026, 12:00 UTC. */
private val HELD_AT: Long = Instant.parse("2026-10-26T12:00:00Z").toEpochMilli()

/** The first probe of a hold with no stated reset. */
private const val FIRST_PROBE_MS = 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
class HoldTryNowTest {
    @Test
    fun `try-now sends the turn still waiting while an earlier one of its login is sending`() = runTest {
        val registry = HoldRegistry()
        val oldest = turn(registry)
        val next = turn(registry)
        val probing = async { oldest.hold(ask(order = 0), Long.MAX_VALUE, CompletableDeferred()) }
        runCurrent()
        val waiting = async { next.hold(ask(order = 1), Long.MAX_VALUE, CompletableDeferred()) }

        assertEquals(HoldEnd.RESUME, probing.await())
        assertEquals(FIRST_PROBE_MS, currentTime, "the oldest turn went on for the login's probe")
        assertFalse(waiting.isCompleted, "one probe goes at a time")

        assertEquals(1, registry.tryNow(), "a turn is held, and the press sends it")
        assertEquals(HoldEnd.RESUME, waiting.await())
        assertEquals(FIRST_PROBE_MS, currentTime, "at once")
        assertEquals(0, registry.tryNow(), "no turn is waiting now")
    }

    private fun TestScope.turn(registry: HoldRegistry) =
        HeldTurn(registry, Waiter { ms -> delay(ms) }, WallClock { HELD_AT + currentTime })

    private fun ask(order: Int) = HoldAsk(
        FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.FIVE_HOUR),
        Position(Moment.BEFORE_COMMIT, false),
        until = null,
        probes = Probes.UNSTATED,
        login = "login-a",
        heldSinceMs = HELD_AT + order,
    )
}
