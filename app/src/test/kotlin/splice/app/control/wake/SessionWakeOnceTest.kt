// One stop is woken once: a second wake needs an answer of the session's own since, a new login, or a later reset that
// the provider stated. And a stop whose limit was over long ago is written down and left alone.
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
import splice.sessions.registry.SessionRoute
import java.nio.file.Path

private const val SECOND = 1_000L
private const val MINUTE = 60 * SECOND
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

/** How long after a wake its turn is refused: never in the same moment, which would not read as a new stop. */
private const val REFUSED_AFTER = 5 * SECOND

/** A head whose pool reads its login as free again and again, while the provider goes on refusing it. */
private const val MISREAD = "misread"

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeOnceTest {
    @TempDir
    lateinit var dir: Path

    private fun TestScope.now(): Long = 2_000 + testScheduler.currentTime

    private fun TestScope.rig(name: String = "one") = WakeRig(dir.resolve(name)) { now() }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** One login's plan: shut for the first [shut] of every [cycle], then open. */
    private data class Plan(val cycle: Long, val shut: Long, val statesReset: Boolean = false) {
        fun open(at: Long): Boolean = at % cycle >= shut

        fun reset(at: Long): Long? = (at - at % cycle + shut).takeIf { statesReset }
    }

    /** A session on [plan], launched on [head] when that has a pool, which reads its login as free by [pool]. */
    private class Worker(val id: String, val plan: Plan, val head: String? = null, val pool: Plan = plan) {
        var tries = true
        var woken = 0
        var answeredAtMs: Long? = null
        private var wokenAtMs = 0L
        private var resetMs: Long? = null
        private var allowed = true

        /** Whether this wake was allowed; the next one needs a reason of its own. */
        fun wake(at: Long): Boolean {
            val reset = resetMs?.let { it in wokenAtMs + 1..at } == true
            val fine = allowed || reset
            allowed = false
            wokenAtMs = at
            woken++
            tries = true
            return fine
        }

        fun loginJoined() {
            allowed = true
        }

        /** What the pool of its head says of its login now. */
        fun read(rig: WakeRig, at: Long) {
            if (head == null) return
            val (now, before) = if (pool.open(at)) rig.serving to rig.refusing else rig.refusing to rig.serving
            now += id
            before -= id
        }

        /** Its next request, if it makes one: answered while the plan is open, and turned away while it is shut. */
        fun step(rig: WakeRig, at: Long) {
            if (!tries) return
            if (plan.open(at)) {
                answeredAtMs = at
                allowed = true
                rig.answered(id, at)
            } else {
                resetMs = plan.reset(at)
                rig.limited(id, at, resetMs, answeredAtMs)
                tries = false
            }
        }
    }

    /** How often "a" is woken before and after its reset at [resetMs], or its fifth hour when it states none. Its login
     *  refuses it every time, while "other" works all along on another login of the same provider. */
    private suspend fun TestScope.spentLogin(name: String, row: Boolean, resetMs: Long?): Pair<Int, Int> {
        val rig = rig(name)
        fun refuse() {
            rig.limited("a", now(), resetMs)
            if (row) rig.endings["a"] = SessionEnding(OutcomeTag.PLAN_LIMIT.wire, null, resetMs, now(), "no pool")
        }
        refuse()
        val wake = rig.wake(backgroundScope)
        wake.start()
        val start = now()
        var met = 0
        var before = 0
        while (now() < start + 8 * HOUR) {
            rig.answered("other", now())
            pass(10 * SECOND)
            if (rig.woken.size > met) {
                met = rig.woken.size
                pass(REFUSED_AFTER)
                refuse()
            }
            if (now() < start + 5 * HOUR - MINUTE) before = met
        }
        wake.stop()
        return before to met - before
    }

    @Test
    fun `a session on a spent login is woken once while others answer on another, and once more at its own reset`() =
        runTest {
            for (row in listOf(false, true)) {
                val resetMs = now() + 5 * HOUR
                assertEquals(1 to 1, spentLogin("reset $row", row, resetMs), "a request row: $row")
                assertEquals(1 to 0, spentLogin("no reset $row", row, resetMs = null), "a request row: $row")
            }
        }

    @Test
    fun `a login that joined before a wake does not repeat it, and one that joins after it does`() = runTest {
        val rig = rig()
        rig.listed += WakeRig.session("a", route = SessionRoute.Head(HEAD))
        rig.limited("a", atMs = 1_500)
        // seatd's answer is lost, but the message arrives, and the login that joined refuses the session too
        rig.seatd.answer = WakeAnswer.Unsure("the answer was lost")
        val wake = rig.wake(backgroundScope)
        wake.start()
        wake.joined(HEAD)
        suspend fun wakesIn(ms: Long): Int {
            var met = rig.seatd.keys.size
            repeat((ms / (10 * SECOND)).toInt()) {
                pass(10 * SECOND)
                if (rig.seatd.keys.size > met) {
                    met = rig.seatd.keys.size
                    pass(REFUSED_AFTER)
                    rig.limited("a", now())
                }
            }
            return rig.seatd.keys.toSet().size
        }
        assertEquals(1, wakesIn(HOUR))
        wake.joined(HEAD)
        assertEquals(2, wakesIn(HOUR))
        wake.stop()
    }

    @Test
    fun `a clock set back to before a session's last answer does not make that an answer to its wake`() = runTest {
        var back = 0L
        val rig = WakeRig(dir) { now() - back }
        pass(3 * HOUR)
        val answeredAtMs = now() - MINUTE
        rig.limited("a", now(), answeredAtMs = answeredAtMs)
        back = 2 * HOUR
        // its login reads as free all along, and refuses it every time
        rig.serving += "a"
        val wake = rig.wake(backgroundScope)
        wake.start()
        var met = 0
        repeat(4 * 60 * 6) {
            pass(10 * SECOND)
            if (rig.woken.size > met) {
                met = rig.woken.size
                pass(REFUSED_AFTER)
                rig.limited("a", now() - back, answeredAtMs = answeredAtMs)
            }
        }
        assertEquals(listOf("a"), rig.woken)
        wake.stop()
    }

    @Test
    fun `over a day of several sessions and logins no stop is woken twice for the same reason`() = runTest {
        val rig = rig()
        val stated = Plan(5 * HOUR, shut = 3 * HOUR, statesReset = true)
        val pooled = Plan(5 * HOUR, shut = 3 * HOUR)
        val unstated = Worker("unstated", Plan(12 * HOUR, shut = 8 * HOUR))
        val misread = Worker("misread", Plan(2 * DAY, shut = 2 * DAY), MISREAD, Plan(50 * MINUTE, shut = 10 * MINUTE))
        val workers = listOf(
            Worker("stated 1", stated),
            Worker("stated 2", stated),
            unstated,
            Worker("always open", Plan(DAY, shut = 0)),
            Worker("pool 1", pooled, HEAD),
            Worker("pool 2", pooled, HEAD),
            misread,
        )
        workers.forEach { worker ->
            worker.head?.let { rig.listed += WakeRig.session(worker.id, route = SessionRoute.Head(it)) }
        }
        val repeats = mutableListOf<Pair<String, Long>>()
        fun step(at: Long) = workers.forEach { worker ->
            worker.read(rig, at)
            // one woken now makes its request at the next step, some seconds after the message
            worker.step(rig, at)
            val woken = rig.woken.count { it == worker.id }
            if (woken > worker.woken && !worker.wake(at)) repeats += worker.id to at
        }
        fun until(hour: Int) {
            while (now() < hour * HOUR) {
                pass(10 * SECOND)
                step(now())
            }
        }
        step(now())
        val wake = rig.wake(backgroundScope)
        wake.start()
        until(hour = 9)
        // its limit was over an hour ago and nothing said so: its person types into it
        unstated.tries = true
        until(hour = 12)
        misread.loginJoined()
        wake.joined(MISREAD)
        until(hour = 24)
        wake.stop()

        assertEquals(emptyList<Pair<String, Long>>(), repeats)
        val expected = mapOf(
            // five stops, each tried once because others answer, and once more at the reset it stated
            "stated 1" to 10,
            "stated 2" to 10,
            // one stop of its own, and one after its person had it working again
            "unstated" to 2,
            "always open" to 0,
            "pool 1" to 5,
            "pool 2" to 5,
            // once when its pool first read as free, and once for the new login
            "misread" to 2,
        )
        assertEquals(expected, workers.associate { it.id to it.woken })
    }

    @Test
    fun `a stop whose limit was over more than a day ago is written down once with the reason and left alone`() =
        runTest {
            val rig = rig()
            pass(14 * DAY)
            rig.limited("stated", atMs = 5_000, resetMs = 5_000 + 2 * HOUR)
            rig.stopped("unstated", atMs = 6_000)
            rig.serving += "unstated"
            rig.limited("recent", atMs = now() - 30 * HOUR, resetMs = now() - 23 * HOUR)
            val wake = rig.wake(backgroundScope)
            wake.start()
            pass(30 * MINUTE)
            assertEquals(listOf("recent"), rig.woken)
            assertEquals(listOf("left-alone", "left-alone", "sending", "woken"), rig.actions().sorted())
            assertEquals(1, rig.logged.count { "left stated alone: its limit was over more than a day ago" in it })
            assertEquals(1, rig.logged.count { "left unstated alone: it stopped more than a day ago" in it })

            // its person takes one up, and it meets a limit of today's
            rig.limited("stated", atMs = now(), resetMs = now() + HOUR)
            pass(HOUR + MINUTE)
            assertEquals(listOf("recent", "stated"), rig.woken)
            wake.stop()
        }

    @Test
    fun `a session that stood for days is woken when its plan serves again or its missing login joins`() = runTest {
        val rig = rig()
        rig.stopped("a", resetMs = HOUR)
        rig.refusing += "a"
        rig.listed += WakeRig.session("signed out")
        rig.endings["signed out"] = SessionEnding(OutcomeTag.AUTH_MISSING.wire, null, null, STOPPED, HEAD)
        val wake = rig.wake(backgroundScope)
        wake.start()
        pass(3 * DAY)
        assertEquals(emptyList<String>(), rig.woken)
        rig.refusing.clear()
        rig.serving += "a"
        pass(2 * MINUTE)
        assertEquals(listOf("a"), rig.woken)
        wake.joined(HEAD)
        pass(2 * MINUTE)
        assertEquals(listOf("a", "signed out"), rig.woken)
        wake.stop()
    }
}
