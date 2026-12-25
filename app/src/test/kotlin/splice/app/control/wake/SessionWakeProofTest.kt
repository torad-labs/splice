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

private const val SECOND = 1_000L
private const val MINUTE = 60 * SECOND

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
        pass(2 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a wake that met the limit again is not repeated because its head serves, only at a later reset`() = runTest {
        val rig = rig()
        rig.stopped("a")
        rig.serving += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE / 2)
        rig.endings["a"] = WakeRig.limit(null, atMs = now())
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(now()), null)
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken)

        rig.serving.clear()
        rig.refusing += "a"
        pass(2 * MINUTE)
        rig.refusing.clear()
        rig.serving += "a"
        pass(5 * MINUTE)
        assertEquals(listOf("a"), rig.woken, "the first wake was sent because the head served, and it was refused")

        rig.endings["a"] = WakeRig.limit(now() + 20 * MINUTE, atMs = now())
        rig.conversations.ends["a"] = ConversationEnd(WakeRig.stop(now()), null)
        pass(19 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        pass(2 * MINUTE)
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
        rig.listed += WakeRig.session("other route", route = SessionRoute.Direct)
        rig.answered("other route", atMs = 200_000)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(10 * MINUTE)
        assertEquals(emptyList<String>(), rig.woken)
        wake.stop()
    }

    @Test
    fun `a newer answer of another session wakes the others, not the one refused after its wake`() = runTest {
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
        pass(20 * MINUTE)
        assertEquals(listOf("a", "b"), rig.woken)

        // its person took it up, it answered and then met the limit again: that is another stop
        rig.limited("a", atMs = now(), answeredAtMs = now() - 1)
        pass(4 * MINUTE)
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
        pass(10_000 + RESET_MARGIN_MS)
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
    fun `a provider that goes on refusing for some seconds after its reset costs no session its only wake`() = runTest {
        // the reset comes right before a look, and right after one
        for (offset in listOf(-2 * SECOND, SECOND)) {
            for ((pool, stated) in listOf(false to true, true to true, true to false)) {
                val case = "$offset, its head reads its login: $pool, the reset is stated: $stated"
                val rig = WakeRig(dir.resolve(case)) { now() }
                val toReset = 10 * MINUTE + offset
                listOf("a", "b").forEach { id ->
                    rig.stopped(id, resetMs = (now() + toReset).takeIf { stated }, atMs = now())
                    if (pool) rig.refusing += id
                }
                val wake = rig.wake(backgroundScope)
                wake.start()
                pass(toReset)
                // the pool reads its login as free in the moment the window resets
                rig.serving += rig.refusing
                rig.refusing.clear()
                pass(MINUTE - 1)
                assertEquals(emptyList<String>(), rig.woken, case)
                pass(2 * MINUTE)
                assertEquals(listOf("a", "b"), rig.woken, case)
                wake.stop()
            }
        }
    }

    @Test
    fun `a splice that starts right after a reset waits as long, unless another login has room before it`() = runTest {
        val rig = rig()
        rig.stopped("just reset", resetMs = 1_500)
        rig.stopped("other login", resetMs = 60 * MINUTE)
        rig.serving += listOf("just reset", "other login")
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(MINUTE - SECOND)
        assertEquals(listOf("other login"), rig.woken)
        pass(MINUTE)
        assertEquals(listOf("other login", "just reset"), rig.woken)
        wake.stop()
    }

    @Test
    fun `a session with a reset of its own goes on after it, however near it is when others show the model serves`() =
        runTest {
            // the minutes to the reset at which it is left standing, without a login pool and with one
            val standing = listOf(false, true).associateWith { pool -> (4..30).filterNot { goesOn(pool, it) } }
            assertEquals(mapOf(false to emptyList<Int>(), true to emptyList()), standing)
        }

    /** Others on the same model are answered all along, and the login of this session only from its reset on. */
    private fun TestScope.goesOn(pool: Boolean, minutes: Int): Boolean {
        val rig = WakeRig(dir.resolve("$pool $minutes")) { now() }
        // a look comes some seconds before each full minute to the reset, and seatd takes longer than that
        val resetMs = now() + minutes * MINUTE + 10 * SECOND
        rig.seatd.takesMs = 15 * SECOND
        rig.limited("a", now(), resetMs)
        if (pool) rig.serving += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        var met = 0
        var wentOn = false
        repeat(40 * 6) {
            rig.answered("other", now())
            pass(10 * SECOND)
            if (rig.woken.size > met) {
                met = rig.woken.size
                pass(5 * SECOND)
                wentOn = now() > resetMs
                if (wentOn) rig.answered("a", now()) else rig.limited("a", now(), resetMs)
            }
        }
        wake.stop()
        return wentOn
    }

    @Test
    fun `a session refused on another login holds the others back for half an hour, however often it is tried`() =
        runTest {
            val rig = rig()
            val wave = (1..8).map { "s$it" }
            wave.forEachIndexed { at, id -> rig.limited(id, atMs = 1_000L + at, resetMs = 10 * MINUTE) }
            val wake = rig.wake(backgroundScope)
            wake.start()
            // those woken answer once and are done, so nothing proves later that the model serves
            var met = 0
            fun answers() {
                rig.woken.drop(met).forEach { rig.answered(it, now()) }
                met = rig.woken.size
            }
            repeat(12 * 6) {
                pass(10 * SECOND)
                answers()
            }
            assertEquals(wave.take(3), rig.woken)

            // it stands at its own login's limit, and others go on writing to it
            repeat(29 * 6) { step ->
                if (step % 30 == 0) rig.limited("other", now(), resetMs = 40 * 60 * MINUTE)
                pass(10 * SECOND)
                answers()
            }
            assertEquals(wave.take(3), rig.woken)
            repeat(6 * 6) {
                pass(10 * SECOND)
                answers()
            }
            assertEquals(wave, rig.woken - "other")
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
