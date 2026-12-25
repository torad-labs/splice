// When a limit counts as over: what a head says of its logins, asked again before every wake, and what other sessions
// show where splice has no head to ask.
package splice.app.control.wake

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.registry.SessionRoute
import java.nio.file.Path

private const val MINUTE = 60_000L
private const val MODEL = "made-up"

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeProofTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.rig() = WakeRig(dir) { 2_000 + testScheduler.currentTime }

    private fun TestScope.now(): Long = 2_000 + testScheduler.currentTime

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** A session past splice whose conversation ends on a limit it met at [atMs]. */
    private fun WakeRig.limited(id: String, atMs: Long, resetMs: Long? = null, answeredAtMs: Long? = null) {
        if (listed.none { it.sessionId == id }) listed += WakeRig.session(id)
        val stop = LimitStop(atMs, LimitWords(resetMs), MODEL, midWork = true, asksPerson = false, answeredAtMs)
        conversations.ends[id] =
            ConversationEnd(stop, answeredAtMs?.let { LastAnswer(MODEL, it) }, MetLimit(MODEL, atMs, resetMs))
    }

    private fun WakeRig.answered(id: String, atMs: Long, model: String = MODEL, route: SessionRoute? = null) {
        listed.removeIf { it.sessionId == id }
        listed += if (route == null) WakeRig.session(id) else WakeRig.session(id, route = route)
        conversations.ends[id] = ConversationEnd(null, LastAnswer(model, atMs))
    }

    @Test
    fun `sessions still in the queue stay there when the first ones spent the new window`() = runTest {
        val rig = rig()
        val all = listOf("a", "b", "c", "d")
        all.forEachIndexed { at, id -> rig.stopped(id, atMs = 1_000L + at) }
        rig.serving += all
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()
        rig.serving.clear()
        rig.refusing += all
        pass(10 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        assertEquals(listOf("sending", "woken"), rig.actions())

        rig.refusing.clear()
        rig.serving += all
        pass(3 * MINUTE)
        assertEquals(all, rig.woken)
        wake.stop()
    }

    @Test
    fun `a reset that passed does not wake a session its head would refuse again`() = runTest {
        val rig = rig()
        rig.stopped("a", resetMs = 5_000)
        rig.refusing += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(5 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        rig.refusing.clear()
        pass(MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a wake that met the limit again is repeated once the head was seen refusing and serves again`() = runTest {
        val rig = rig()
        rig.stopped("a")
        rig.serving += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE / 2)
        rig.endings["a"] = WakeRig.limit(null, atMs = now())
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(now()), null)
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken, "nothing says that the limit it met was over since")

        rig.serving.clear()
        rig.refusing += "a"
        pass(2 * MINUTE)
        rig.refusing.clear()
        rig.serving += "a"
        pass(5 * MINUTE)
        assertEquals(listOf("a", "a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `an answer that was already on its way does not end a limit, one well after the last refusal does`() = runTest {
        val rig = rig()
        rig.limited("a", atMs = 1_500)
        rig.answered("other", atMs = 25_000)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE)
        rig.limited("late", atMs = 78_000)
        rig.answered("other", atMs = 130_000)
        pass(4 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken, "the model still refused a session a minute before that answer")

        rig.answered("other", atMs = 300_000)
        pass(2 * MINUTE)
        assertEquals(listOf("a", "late"), rig.woken)
        assertEquals("[splice] Your plan takes requests again. Continue where you left off.", rig.seatd.sent[0].second)
        wake.stop()
    }

    @Test
    fun `an answer from another model or another route is no proof`() = runTest {
        val rig = rig()
        rig.limited("a", atMs = 1_500)
        rig.answered("other model", atMs = 200_000, model = "another")
        rig.answered("other route", atMs = 200_000, route = SessionRoute.Direct)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(10 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        wake.stop()
    }

    @Test
    fun `a wake that met the limit again waits for a newer proof, and the others wait with it`() = runTest {
        val rig = rig()
        rig.limited("a", atMs = 1_500)
        rig.limited("b", atMs = 1_600)
        rig.answered("other", atMs = 190_000)
        val wake = rig.wake(backgroundScope)
        wake.start()
        runCurrent()
        assertEquals(listOf("a"), rig.woken)
        pass(MINUTE / 4)
        rig.limited("a", atMs = now())
        pass(10 * MINUTE)
        assertEquals(listOf("a"), rig.woken)

        rig.answered("other", atMs = now())
        pass(2 * MINUTE)
        assertEquals(listOf("a", "b", "a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `when the first session woken at the reset is refused, the others wait for the new reset`() = runTest {
        val rig = rig()
        rig.limited("a", atMs = 1_500, resetMs = 10_000)
        rig.limited("b", atMs = 1_600, resetMs = 10_000)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(10_000)
        assertEquals(listOf("a"), rig.woken)
        val newReset = now() + 20 * MINUTE
        rig.limited("a", atMs = now(), resetMs = newReset)
        pass(15 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        pass(10 * MINUTE)
        assertEquals(setOf("a", "b"), rig.woken.drop(1).toSet())
        wake.stop()
    }

    @Test
    fun `an error in words splice does not know counts only where its own row says a plan limit ended the turn`() =
        runTest {
            val rig = rig()
            val odd = WakeRig.stop(1_200).copy(unknown = "API error: Your allowance is used up.")
            rig.stopped("limited")
            rig.conversations.ends["limited"] = ConversationEnd(odd, null)
            rig.listed += WakeRig.session("no row")
            rig.conversations.ends["no row"] = ConversationEnd(odd, null)
            rig.stopped("much later")
            rig.conversations.ends["much later"] = ConversationEnd(odd.copy(atMs = 500_000), null)
            rig.serving += listOf("limited", "no row", "much later")
            val wake = rig.wake(backgroundScope)
            wake.start()
            pass(5 * MINUTE)
            assertEquals(listOf("limited"), rig.woken)
            assertEquals(1, rig.logged.count { "Your allowance is used up." in it })
            wake.stop()
        }
}
