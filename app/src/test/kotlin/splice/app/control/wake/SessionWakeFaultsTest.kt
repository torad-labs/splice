// What a wake does when something around it fails: seatd, one session's conversation, or a step nobody foresaw.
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
import splice.app.control.SessionTurnEnded
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import java.util.concurrent.ExecutionException

private const val MINUTE = 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeFaultsTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.rig(vararg stopped: String) = WakeRig(dir) { 2_000 + testScheduler.currentTime }.also { rig ->
        stopped.forEachIndexed { at, id -> rig.stopped(id, atMs = 1_000L + at) }
        rig.serving += stopped
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `a wave that met a seatd that takes nothing is woken in full once it does`() = runTest {
        val rig = rig("a", "b", "c", "d")
        rig.seatd.answer = WakeAnswer.Refused("seatd could not store it")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(10 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        assertEquals(List(4) { "sending" }, rig.actions())
        assertEquals(4, rig.logged.count { "seatd could not store it" in it }, "logged once a session")

        rig.seatd.answer = WakeAnswer.Taken
        pass(3 * MINUTE)
        assertEquals(listOf("a", "b", "c", "d"), rig.woken)
        assertEquals(4, rig.seatd.keys.toSet().size)
        assertEquals(4, rig.actions().count { it == "woken" })
        wake.stop()
    }

    @Test
    fun `a send that may have arrived keeps its slot and is repeated in its own words`() = runTest {
        val rig = rig("a", "b")
        rig.seatd.answer = WakeAnswer.Unsure("the answer was lost")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE / 2 - 1)
        assertEquals(1, rig.seatd.keys.size)

        rig.seatd.answer = WakeAnswer.Taken
        // its stated reset passes meanwhile, which another note would say in other words
        rig.endings["a"] = WakeRig.limit(3_000, atMs = 1_000)
        rig.serving -= "a"
        pass(3 * MINUTE)
        assertEquals(setOf("a", "b"), rig.woken.toSet())
        val toA = rig.seatd.texts.filter { it.first == "a" }.map { it.second }
        assertEquals(2, toA.size)
        assertEquals(1, toA.toSet().size)
        wake.stop()
    }

    @Test
    fun `sends that never get a clear answer do not take the turns of the other sessions`() = runTest {
        val rig = rig("stuck 1", "stuck 2", "healthy")
        listOf("stuck 1", "stuck 2").forEach { rig.seatd.answers[it] = WakeAnswer.Unsure("the answer was lost") }
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(2 * MINUTE)
        assertEquals(listOf("healthy"), rig.woken)

        pass(10 * MINUTE)
        rig.stopped("later", atMs = 2_000 + testScheduler.currentTime)
        rig.serving += "later"
        pass(2 * MINUTE)
        assertEquals(listOf("healthy", "later"), rig.woken)

        rig.seatd.answers.clear()
        pass(3 * MINUTE)
        assertEquals(setOf("healthy", "later", "stuck 1", "stuck 2"), rig.woken.toSet())
        assertEquals(4, rig.seatd.keys.toSet().size)
        wake.stop()
    }

    @Test
    fun `a daemon that ended between writing the send down and its answer repeats it under the same key`() = runTest {
        val rig = rig("a")
        rig.seatd.answer = WakeAnswer.Unsure("the daemon ended")
        val first = rig.wake(backgroundScope)
        first.start()
        runCurrent()
        first.stop()

        rig.seatd.answer = WakeAnswer.Taken
        val second = rig.wake(backgroundScope)
        second.start()
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        assertEquals(1, rig.seatd.keys.toSet().size)
        assertEquals(listOf("sending", "woken"), rig.actions())
        second.stop()
    }

    @Test
    fun `a session without a way in is given up only when that lasts`() = runTest {
        val rig = rig("starting", "no seat")
        rig.seatd.seats["starting"] = Seat.None("no inbox")
        rig.seatd.seats["no seat"] = Seat.None("no seat holds this session")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(2 * MINUTE)
        assertEquals(emptyList<String>(), rig.actions())
        rig.seatd.seats.remove("starting")
        pass(20 * MINUTE)
        assertEquals(listOf("starting"), rig.woken)
        assertEquals(listOf("sending", "woken", "could-not-be-woken"), rig.actions())
        wake.stop()
    }

    @Test
    fun `a conversation that cannot be read leaves the other sessions their wake and is logged once`() = runTest {
        val rig = rig("a", "unreadable", "b")
        rig.untouched = SessionTurnEnded { record, _ ->
            if (record.sessionId == "unreadable") throw AccessDeniedException("made-up") else true
        }
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(30 * MINUTE)
        assertEquals(listOf("a", "b"), rig.woken)
        assertEquals(1, rig.logged.count { "unreadable" in it })
        wake.stop()
    }

    @Test
    fun `an error nobody foresaw costs its session one try and nobody else a wake`() = runTest {
        val rig = rig("a", "b")
        rig.seatd.whileAsked["a"] = Runnable {
            rig.seatd.whileAsked.remove("a")
            throw ExecutionException("made-up", null)
        }
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(5 * MINUTE)
        assertEquals(setOf("a", "b"), rig.woken.toSet())
        assertTrue(rig.logged.any { "a: failed" in it })
        rig.stopped("later", atMs = 2_000 + testScheduler.currentTime)
        rig.serving += "later"
        pass(2 * MINUTE)
        assertTrue("later" in rig.woken)
        wake.stop()
    }
}
