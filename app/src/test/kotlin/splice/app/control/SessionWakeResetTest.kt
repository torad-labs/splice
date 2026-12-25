package splice.app.control

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.wake.ConversationEnd
import splice.app.control.wake.HEAD
import splice.app.control.wake.LimitWords
import splice.app.control.wake.RESET_MARGIN_MS
import splice.app.control.wake.WakeRig
import splice.core.perf.OutcomeTag
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingRecovery
import java.nio.file.Path

private const val RESET_PASSED = "[splice] test's stated reset has passed. Continue where you left off."

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeResetTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.rig(id: String, ending: SessionEnding?, state: String = "idle"): WakeRig {
        val rig = WakeRig(dir.resolve("${testScheduler.currentTime}")) { 2_000 + testScheduler.currentTime }
        rig.listed += WakeRig.session(id, state)
        ending?.let { rig.endings[id] = it }
        return rig
    }

    private fun notes(rig: WakeRig): List<String> = rig.seatd.sent.map { it.second }

    @Test
    fun `a restarted held session receives one note a minute after its recorded reset`() = runTest {
        val rig = rig("waiting", SessionEnding(OutcomeTag.RESTARTED.wire, "one", 11_000, 1_000, HEAD))
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()
        advanceTimeBy(8_999 + RESET_MARGIN_MS)
        runCurrent()
        assertEquals(emptyList<String>(), notes(rig))
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(RESET_PASSED), notes(rig))
        wake.joined(HEAD)
        advanceTimeBy(300_000)
        assertEquals(1, notes(rig).size)
        wake.stop()
    }

    @Test
    fun `a restarted transient hold wakes after its probe time without announcing a quota reset`() = runTest {
        val recovery = SessionEndingRecovery(resumeAtMs = 122_000)
        val ending = SessionEnding(OutcomeTag.RESTARTED.wire, "one", null, 1_000, HEAD, recovery = recovery)
        val rig = rig("waiting", ending)
        val wake = rig.wake(backgroundScope)
        wake.start()
        advanceTimeBy(120_000 + RESET_MARGIN_MS)
        assertEquals(emptyList<String>(), notes(rig))
        runCurrent()
        assertEquals(listOf("[splice] test can be tried again. Continue where you left off."), notes(rig))
        wake.stop()
    }

    @Test
    fun `a reset beyond seven days still wakes an untouched session and never one its person resumed`() = runTest {
        val reset = 8L * 24 * 60 * 60 * 1_000
        val rig = rig("untouched", WakeRig.limit(reset))
        listOf("touched", "stopped").forEach {
            rig.listed += WakeRig.session(it)
            rig.endings[it] = WakeRig.limit(reset)
        }
        rig.untouched = SessionTurnEnded { record, _ -> record.sessionId != "touched" }
        val wake = rig.wake(backgroundScope)
        wake.acted("stopped")
        wake.start()
        runCurrent()
        advanceTimeBy(reset - 2_000 + RESET_MARGIN_MS)
        runCurrent()
        assertEquals(listOf("untouched"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a new login wakes a single-login client's own retry and leaves a pooled retry to itself`() = runTest {
        val sent = mutableListOf<String>()
        for (pooled in listOf(false, true)) {
            val now = 2_000 + testScheduler.currentTime
            val rig = rig("waiting", WakeRig.limit(now + 9_000, now - 1), state = "busy")
            // the client is still inside its retry, so its conversation does not end at the limit yet
            rig.conversations.otherwise = null
            rig.pooled = SessionHeadPooled { pooled }
            val wake = rig.wake(backgroundScope)
            wake.start()
            runCurrent()
            advanceTimeBy(9_000 + RESET_MARGIN_MS)
            runCurrent()
            wake.joined(HEAD)
            runCurrent()
            wake.stop()
            sent += notes(rig)
        }
        assertEquals(listOf("[splice] test has a new login. Continue where you left off."), sent)
    }

    @Test
    fun `a late old event cannot replace a newer reset`() = runTest {
        val id = "waiting-session"
        val old = WakeRig.limit(5_000, 1_000)
        var changed: SessionWakeEvent? = null
        val rig = rig(id, null)
        rig.observers = SessionWakeObservers { listener -> changed = listener; emptyList() }
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()
        val newer = old.copy(resetMs = 10_000, atMs = 2_000)
        rig.endings[id] = newer
        requireNotNull(changed).ended(id, newer)
        requireNotNull(changed).ended(id, old)
        runCurrent()
        advanceTimeBy(8_000 + RESET_MARGIN_MS)
        runCurrent()
        assertEquals(listOf(RESET_PASSED), notes(rig))
        wake.stop()
    }

    @Test
    fun `a newer clean turn cancels the wake restored at daemon start`() = runTest {
        val rig = rig("waiting", WakeRig.limit(11_000))
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()
        rig.endings.clear()
        rig.conversations.otherwise = null
        advanceTimeBy(9_000 + RESET_MARGIN_MS)
        runCurrent()
        assertEquals(emptyList<String>(), notes(rig))
        wake.stop()
    }

    @Test
    fun `a limit only the conversation shows wakes a minute after the reset its text names`() = runTest {
        val rig = rig("native", null)
        val stop = WakeRig.stop().copy(words = LimitWords(62_000))
        rig.conversations.ends["native"] = ConversationEnd(stop, null)
        val wake = rig.wake(backgroundScope)
        wake.start()
        advanceTimeBy(59_999 + RESET_MARGIN_MS)
        assertEquals(emptyList<String>(), notes(rig))
        advanceTimeBy(2)
        assertEquals(listOf("[splice] Your plan's stated reset has passed. Continue where you left off."), notes(rig))
        wake.stop()
    }
}
