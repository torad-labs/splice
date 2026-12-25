// The wakes splice sent before `sessionWake` existed go on as they were on its default, "list": only what came with
// the setting is listed. No text here comes from a real conversation.
package splice.app.control.wake

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.KnobWords
import splice.core.perf.OutcomeTag
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingRecovery
import splice.sessions.note.NoteOutcome
import splice.sessions.registry.SessionRoute
import java.nio.file.Path

private const val MINUTE = 60_000L
private const val DAY = 86_400_000L

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeStandingTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.rig() = WakeRig(dir) { 2_000 + testScheduler.currentTime }.apply {
        setting = KnobWords.WAKE_LIST
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `as installed a new login, a stated reset and the end of a restart's hold still wake a session`() = runTest {
        val rig = rig()
        rig.stopped("reset", resetMs = 3 * MINUTE)
        rig.stopped("held at the restart")
        val hold = SessionEndingRecovery(resumeAtMs = MINUTE)
        rig.endings["held at the restart"] =
            SessionEnding(OutcomeTag.RESTARTED.wire, "one", null, STOPPED, HEAD, recovery = hold)
        rig.stopped("login")
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(2 * MINUTE)
        assertEquals(listOf("held at the restart"), rig.woken)
        pass(3 * MINUTE)
        assertEquals(listOf("held at the restart", "reset"), rig.woken)
        wake.joined(HEAD)
        pass(5 * MINUTE)
        assertEquals(
            listOf(
                "held at the restart" to "[splice] test can be tried again. Continue where you left off.",
                "reset" to "[splice] test's stated reset has passed. Continue where you left off.",
                "login" to "[splice] test has a new login. Continue where you left off.",
            ),
            rig.seatd.sent,
        )
        wake.stop()
    }

    @Test
    fun `as installed a limit that only the conversation tells of, or that ends before its reset, is listed`() =
        runTest {
            val rig = rig()
            rig.limited("past splice", atMs = STOPPED, resetMs = MINUTE)
            rig.stopped("another login has room", resetMs = DAY)
            rig.serving += "another login has room"
            val wake = rig.wake(backgroundScope)

            wake.start()
            pass(5 * MINUTE)
            assertEquals(emptyList<String>(), rig.woken)
            assertEquals(listOf("would-wake", "would-wake"), rig.actions())
            wake.stop()
        }

    @Test
    fun `a wake that was only listed does not use up the one its reset or a new login brings`() = runTest {
        val rig = rig()
        rig.stopped("reset", resetMs = 30 * MINUTE)
        rig.stopped("login", resetMs = DAY)
        rig.serving += listOf("reset", "login")
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(5 * MINUTE)
        assertEquals(listOf("would-wake", "would-wake"), rig.actions())
        pass(30 * MINUTE)
        assertEquals(listOf("reset"), rig.woken)
        wake.joined(HEAD)
        pass(5 * MINUTE)
        assertEquals(listOf("reset", "login"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a new login wakes a session that stood for days at a limit without a reset`() = runTest {
        val rig = rig()
        rig.stopped("a")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(3 * DAY)
        wake.joined(HEAD)
        pass(2 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a session outside a seat takes its note once on its own inbox, however that ends`() = runTest {
        val rig = rig()
        listOf("terminal", "seatd down", "half written").forEach { rig.stopped(it, resetMs = MINUTE) }
        rig.seatd.seats["terminal"] = Seat.None("no seat holds this session")
        rig.seatd.seats["seatd down"] = Seat.Unknown("connection refused")
        rig.seatd.seats["half written"] = Seat.None("no seat holds this session")
        rig.inboxes.answers["terminal"] = NoteOutcome.Submitted
        rig.inboxes.answers["seatd down"] = NoteOutcome.Submitted
        rig.inboxes.answers["half written"] = NoteOutcome.Failed("broken pipe")
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(30 * MINUTE)
        val note = "[splice] test's stated reset has passed. Continue where you left off."
        assertEquals(listOf("seatd down" to note, "terminal" to note), rig.inboxes.sent.sortedBy { it.first })
        assertEquals(listOf("could-not-be-woken", "woken", "woken"), rig.actions().sorted())
        assertEquals(emptyList<String>(), rig.woken)
        wake.stop()
    }

    @Test
    fun `a hold that a restart cut is taken up whatever error its client ended on, and again after a second one`() =
        runTest {
            val rig = rig()
            rig.stopped("a")
            fun cut(atMs: Long) {
                val hold = SessionEndingRecovery(resumeAtMs = atMs + 10 * MINUTE)
                rig.endings["a"] = SessionEnding(OutcomeTag.RESTARTED.wire, "one", null, atMs, HEAD, recovery = hold)
                // the client gave up minutes later on an error that names no limit, so no stop is read
                rig.conversations.ends["a"] = ConversationEnd(null, null)
            }
            cut(STOPPED)
            val wake = rig.wake(backgroundScope)
            wake.start()
            pass(15 * MINUTE)
            assertEquals(listOf("a"), rig.woken)
            cut(2_000 + testScheduler.currentTime)
            pass(15 * MINUTE)
            assertEquals(listOf("a", "a"), rig.woken)
            wake.stop()
        }

    @Test
    fun `a new login still wakes the sessions whose turn came while it was spent`() = runTest {
        val rig = rig()
        rig.stopped("first", resetMs = 3 * DAY)
        rig.stopped("second", resetMs = 3 * DAY, atMs = STOPPED + 1)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE)
        wake.joined(HEAD)
        pass(1)
        rig.refusing += "second"
        pass(5 * MINUTE)
        assertEquals(listOf("first"), rig.woken)
        rig.refusing.clear()
        rig.serving += "second"
        pass(5 * MINUTE)
        assertEquals(listOf("first", "second"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a session that could not be reached is tried again at its reset`() = runTest {
        val rig = rig()
        rig.stopped("a", resetMs = 60 * MINUTE)
        rig.seatd.seats["a"] = Seat.None("no seat holds this session")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE)
        wake.joined(HEAD)
        pass(10 * MINUTE)
        assertEquals(listOf("could-not-be-woken"), rig.actions())
        rig.seatd.seats.clear()
        pass(60 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a note that its seat turns down goes to the session's own inbox`() = runTest {
        val rig = rig()
        rig.stopped("a", resetMs = MINUTE)
        rig.seatd.answer = WakeAnswer.Refused("the seat takes no messages")
        rig.inboxes.answers["a"] = NoteOutcome.Submitted
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(10 * MINUTE)
        assertEquals(listOf("a"), rig.inboxes.sent.map { it.first })
        assertEquals(listOf("sending", "woken"), rig.actions())
        wake.stop()
    }

    @Test
    fun `a session reopened past splice is not told to go on for the plan it left`() = runTest {
        val rig = rig()
        rig.stopped("a", resetMs = MINUTE)
        rig.listed.replaceAll { it.copy(route = SessionRoute.Direct) }
        val wake = rig.wake(backgroundScope)
        wake.start()
        wake.joined(HEAD)
        pass(10 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken + rig.actions())
        wake.stop()
    }

    @Test
    fun `with transcripts off splice's own row still wakes at its reset, and lists nothing else`() = runTest {
        val rig = rig()
        rig.stopped("reset", resetMs = MINUTE)
        rig.stopped("freed", resetMs = DAY)
        rig.conversations.ends.clear()
        rig.conversations.otherwise = null
        rig.serving += "freed"
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(10 * MINUTE)
        assertEquals(listOf("reset"), rig.woken)
        assertEquals(listOf("sending", "woken"), rig.actions())
        wake.stop()
    }
}
