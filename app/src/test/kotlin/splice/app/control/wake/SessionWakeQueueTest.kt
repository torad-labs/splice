package splice.app.control.wake

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.KnobWords
import splice.core.perf.OutcomeTag
import splice.sessions.registry.SessionStatus
import java.nio.file.Files
import java.nio.file.Path

private const val MINUTE = 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeQueueTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.rig() = WakeRig(dir) { 2_000 + testScheduler.currentTime }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun actions(rig: WakeRig): List<String> =
        Files.readAllLines(rig.ledger).map { it.substringAfter("\"action\":\"").substringBefore('"') }

    @Test
    fun `sessions whose head serves again wake two a minute, the one cut in the middle of work first`() = runTest {
        val rig = rig()
        rig.stopped("oldest", atMs = 1_000)
        rig.stopped("later", atMs = 1_200)
        rig.stopped("working", atMs = 1_500, midWork = true)
        rig.serving += listOf("oldest", "later", "working")
        val wake = rig.wake(backgroundScope)

        wake.start()
        runCurrent()
        assertEquals(listOf("working"), rig.woken)
        pass(29_999)
        assertEquals(listOf("working"), rig.woken)
        pass(1)
        assertEquals(listOf("working", "oldest"), rig.woken)
        pass(30_000)
        assertEquals(listOf("working", "oldest", "later"), rig.woken)
        pass(10 * MINUTE)
        assertEquals(3, rig.woken.size)
        assertEquals("[splice] test takes requests again. Continue where you left off.", rig.seatd.sent.first().second)
        wake.stop()
    }

    @Test
    fun `as installed it only lists whom it would wake, once, and turning it on wakes only later stops`() = runTest {
        val rig = rig()
        rig.setting = KnobWords.WAKE_LIST
        rig.stopped("a")
        rig.serving += listOf("a", "b")
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(5 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        assertEquals(listOf("would-wake"), actions(rig))
        rig.setting = KnobWords.WAKE_ON
        rig.stopped("b", atMs = 2_000 + testScheduler.currentTime)
        pass(2 * MINUTE)
        assertEquals(listOf("b"), rig.woken)
        assertEquals(listOf("would-wake", "sending", "woken"), actions(rig))
        wake.stop()
    }

    @Test
    fun `off does nothing at all`() = runTest {
        val rig = rig()
        rig.setting = KnobWords.WAKE_OFF
        rig.stopped("a", resetMs = 10_000)
        rig.serving += "a"
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(5 * MINUTE)
        wake.joined(HEAD)
        pass(MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        assertTrue(Files.notExists(rig.ledger))
        wake.stop()
    }

    @Test
    fun `a daemon restart does not wake a session twice for one stop`() = runTest {
        val rig = rig()
        rig.stopped("a")
        rig.serving += "a"
        val first = rig.wake(backgroundScope)
        first.start()
        pass(MINUTE)
        first.stop()

        val second = rig.wake(backgroundScope)
        second.start()
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        second.stop()
    }

    @Test
    fun `a wake that met the limit again is one stop until the session answered`() = runTest {
        val rig = rig()
        rig.stopped("a")
        rig.serving += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE)

        // the wake, and every message others send meanwhile, ends at the limit again
        rig.endings["a"] = WakeRig.limit(null, atMs = 50_000)
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(50_000), null)
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken)

        val now = 2_000 + testScheduler.currentTime
        rig.endings["a"] = WakeRig.limit(null, atMs = now)
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(now, answeredAtMs = now - 1), null)
        pass(2 * MINUTE)
        assertEquals(listOf("a", "a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `what changed while a session waited its turn is seen right before sending`() = runTest {
        val rig = rig()
        rig.stopped("first", midWork = true)
        rig.stopped("moved on")
        rig.stopped("stopped by its person")
        rig.stopped("closed")
        rig.stopped("went on while seatd was asked")
        rig.seatd.whileAsked["went on while seatd was asked"] = Runnable {
            rig.conversations.ends["went on while seatd was asked"] = ConversationEnd(null, Answered(null, 4_000))
        }
        rig.serving += rig.listed.mapNotNull { it.sessionId }
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()

        rig.conversations.ends["moved on"] = ConversationEnd(null, Answered(null, 3_000))
        pass(1)
        wake.acted("stopped by its person")
        rig.listed.removeIf { it.sessionId == "closed" }
        pass(5 * MINUTE)
        assertEquals(listOf("first"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a session that ended by itself, asks its person, or whose helper met the limit is left alone`() = runTest {
        val rig = rig()
        listOf("clean", "question", "dialog", "helper").forEach { rig.stopped(it) }
        rig.endings["clean"] = WakeRig.limit(null).copy(outcome = OutcomeTag.OK.wire)
        rig.conversations.ends["question"] = ConversationEnd(WakeRig.stop(asks = true), null)
        rig.conversations.ends["helper"] = ConversationEnd(null, Answered(null, 900))
        rig.listed.replaceAll {
            if (it.sessionId == "dialog") it.copy(status = SessionStatus("waiting")) else it
        }
        rig.serving += rig.listed.mapNotNull { it.sessionId }
        val wake = rig.wake(backgroundScope)

        wake.start()
        wake.joined(HEAD)
        pass(5 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        assertTrue(Files.notExists(rig.ledger))
        wake.stop()
    }

    @Test
    fun `a session seatd cannot reach is listed once, and one seatd did not answer for is tried again`() = runTest {
        val rig = rig()
        rig.stopped("no seat")
        rig.stopped("seatd down")
        rig.serving += listOf("no seat", "seatd down")
        rig.seatd.seats["no seat"] = Seat.None("no seat holds this session")
        rig.seatd.seats["seatd down"] = Seat.Unknown("connection refused")
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(3 * MINUTE)
        assertEquals(listOf("could-not-be-woken"), actions(rig))
        assertTrue("no seat holds this session" in Files.readString(rig.ledger))
        rig.seatd.seats.remove("seatd down")
        pass(MINUTE)
        assertEquals(listOf("seatd down"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a send that failed is final, because the message may have arrived`() = runTest {
        val rig = rig()
        rig.stopped("a")
        rig.serving += "a"
        rig.seatd.refusal = "the answer was lost"
        val wake = rig.wake(backgroundScope)

        wake.start()
        pass(5 * MINUTE)
        assertEquals(1, rig.seatd.keys.size)
        assertEquals(listOf("sending", "could-not-be-woken"), actions(rig))
        wake.stop()
    }

    @Test
    fun `a Gemini stop with no request row wakes once its model answers another session`() = runTest {
        val rig = rig()
        val quota = LimitStop(1_500, LimitWords(9_000_000), gemini = true, "made-up", true, false, null)
        rig.listed += listOf(WakeRig.session("a"), WakeRig.session("other"))
        rig.conversations.ends["a"] = ConversationEnd(quota, Answered("made-up", 1_400))
        rig.conversations.ends["other"] = ConversationEnd(null, Answered("another model", 1_900))
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(2 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)

        rig.conversations.ends["other"] = ConversationEnd(null, Answered("made-up", 60_000))
        pass(MINUTE)
        val note = "[splice] Gemini takes requests again. Continue where you left off."
        assertEquals(listOf("a" to note), rig.seatd.sent)
        wake.stop()
    }
}
