// Which endings a wake follows, and how often: one that comes back after every wake is woken once, whatever it is.
package splice.app.control.wake

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.OutcomeTag
import splice.sessions.http.SessionEnding
import java.nio.file.Path

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeRepeatTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.now(): Long = 2_000 + testScheduler.currentTime

    private fun TestScope.rig(name: String = "one") = WakeRig(dir.resolve(name)) { now() }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** The session's own turn ends on [outcome] now, and the provider states a reset [resetInMs] ahead. */
    private fun TestScope.ends(rig: WakeRig, outcome: OutcomeTag, resetInMs: Long) {
        val at = now()
        rig.endings["a"] = SessionEnding(outcome.wire, "one", at + resetInMs, at, HEAD)
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(at), null)
    }

    /** How often a session is woken in [ms] when every wake ends the same way again, a few seconds later. */
    private suspend fun TestScope.wakes(outcome: OutcomeTag, resetInMs: Long, serves: Boolean, ms: Long): Int {
        val rig = rig("$outcome $serves")
        rig.listed += WakeRig.session("a")
        if (serves) rig.serving += "a"
        ends(rig, outcome, resetInMs)
        val wake = rig.wake(backgroundScope)
        wake.start()
        var met = 0
        repeat((ms / MINUTE).toInt() * 4) {
            pass(MINUTE / 4)
            if (rig.woken.size > met) {
                met = rig.woken.size
                ends(rig, outcome, resetInMs)
            }
        }
        wake.stop()
        return met
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an ending that comes back after every wake is woken at most once`() = runTest {
        for (serves in listOf(true, false)) {
            val expected = listOf(
                OutcomeTag.PLAN_LIMIT to 1,
                OutcomeTag.ALL_ACCOUNTS_EXHAUSTED to 1,
                OutcomeTag.RATE_LIMITED to 1,
                OutcomeTag.UPSTREAM_FAILED to 0,
                OutcomeTag.TURN_CAP to 0,
            )
            val counted = expected.map { (outcome, _) -> outcome to wakes(outcome, 40_000, serves, ms = 5 * HOUR) }
            assertEquals(expected, counted, "the head serves: $serves")
        }
    }

    @Test
    fun `a helper's later failure does not hide the limit its session stands at`() = runTest {
        val rig = rig()
        rig.listed += WakeRig.session("a")
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop().copy(words = LimitWords(30_000)), null)
        rig.endings["a"] = SessionEnding(OutcomeTag.UPSTREAM_FAILED.wire, "one", null, STOPPED + 500, HEAD)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(2 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }
}
