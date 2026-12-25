package splice.app.control

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.wake.ConversationEnd
import splice.app.control.wake.Seat
import splice.app.control.wake.WakeRig
import splice.auth.WiredAccount
import splice.auth.WiredAccountQuota
import splice.auth.claude.ClaudePoolChanges
import splice.auth.claude.LoginJoined
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.perf.OutcomeTag
import splice.core.topology.LaunchDoor
import splice.sessions.http.SessionEnding
import splice.sessions.registry.SessionRoute
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWakeTest {
    private class Auth : RefreshableAuthProvider {
        override suspend fun credentials(): Credentials = Credentials.Bearer("t")
        override suspend fun refresh(): Credentials = credentials()
        override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
    }

    private fun WakeRig.session(id: String, head: String, outcome: OutcomeTag, state: String = "idle") {
        listed += WakeRig.session(id, state, SessionRoute.Head(head))
        endings[id] = ending(outcome, head)
    }

    private fun account(label: String, dir: Path) =
        WiredAccount(label, label == "one", Auth(), WiredAccountQuota(dir.resolve("$label.json")))

    /** Two logins join the claude head, minutes apart. */
    private fun join(rig: WakeRig, dir: Path) = runTest {
        val wake = rig.wake(backgroundScope)
        wake.acted("stopped")
        val pool = ClaudePoolChanges(LoginJoined(wake::joined))
        pool.view("claude", listOf(account("one", dir)))
        pool.accounts("claude", listOf(account("one", dir), account("two", dir)))
        advanceTimeBy(BETWEEN_JOINS_MS)
        pool.accounts("claude", listOf(account("one", dir), account("two", dir), account("three", dir)))
        advanceTimeBy(BETWEEN_JOINS_MS)
        wake.stop()
    }

    @Test
    fun `adding an account releases the sessions the limit stopped, once, and no other`(@TempDir dir: Path) {
        val rig = WakeRig(dir) { NOW }
        rig.session("a", "claude", OutcomeTag.PLAN_LIMIT)
        rig.session("b", "claude", OutcomeTag.ALL_ACCOUNTS_EXHAUSTED)
        rig.session("c", "claude", OutcomeTag.PLAN_LIMIT)
        // a Desktop session has no head of its own: the head that ended its last request is the one that joined
        rig.listed += WakeRig.session("desktop")
        rig.endings["desktop"] = ending(OutcomeTag.PLAN_LIMIT, "claude")
        rig.session("stopped", "claude", OutcomeTag.PLAN_LIMIT)
        rig.session("elsewhere", "claudex", OutcomeTag.PLAN_LIMIT)
        rig.session("outage", "claude", OutcomeTag.UPSTREAM_FAILED)
        rig.listed += WakeRig.session("clean", route = SessionRoute.Head("claude"))
        rig.conversations.ends["clean"] = ConversationEnd(null, null)
        rig.seatd.seats["c"] = Seat.None("no way in")

        join(rig, dir)

        // Failure-handling slice 2: the note is the session note every line comes from, naming the head the login
        // joined (final-design.md section 10, "Session note at a new login").
        val note = "[splice] claude has a new login. Continue where you left off."
        assertEquals(listOf("a" to note, "b" to note, "desktop" to note), rig.seatd.sent)
        assertEquals(
            listOf(
                "[session-wake] released a on claude",
                "[session-wake] released b on claude",
                "[session-wake] c waits for seatd: no way in",
                "[session-wake] released desktop on claude",
            ),
            rig.logged,
        )
    }

    @Test
    fun `a pooled session in its own retry, or escaped by its person, is left alone when logins join`(
        @TempDir dir: Path,
    ) {
        val rig = WakeRig(dir) { NOW }
        rig.session("waiting", "claude", OutcomeTag.PLAN_LIMIT, state = "busy")
        rig.session("escaped", "claude", OutcomeTag.PLAN_LIMIT)
        rig.untouched = SessionTurnEnded { record, _ -> record.sessionId != "escaped" }

        join(rig, dir)

        assertEquals(emptyList<Pair<String, String>>(), rig.seatd.sent)
        assertEquals(
            listOf(
                "[session-wake] left waiting to its own retry on claude",
                "[session-wake] left escaped to the person who took it up on claude",
                "[session-wake] left waiting to its own retry on claude",
                "[session-wake] left escaped to the person who took it up on claude",
            ),
            rig.logged,
        )
    }

    /** A door session names no head, so its record alone never says whose limit it waits on: its newest ending does. */
    @Test
    fun `a new login releases the door session its provider stopped, and not one another provider stopped`(
        @TempDir dir: Path,
    ) {
        val door = SessionRoute.Door(LaunchDoor("claude", "http://127.0.0.1:3096/door", machine = null))
        val rig = WakeRig(dir) { NOW }
        mapOf("a" to "claude", "elsewhere" to "codex").forEach { (id, provider) ->
            rig.listed += WakeRig.session(id, route = door)
            rig.endings[id] = ending(OutcomeTag.PLAN_LIMIT, provider)
        }

        join(rig, dir)

        assertEquals(listOf("a"), rig.woken)
        assertEquals(listOf("[session-wake] released a on claude"), rig.logged)
    }

    private fun ending(outcome: OutcomeTag, head: String) = SessionEnding(outcome.wire, "one", null, ENDED, head)

    private companion object {
        const val ENDED = 1_000L
        const val NOW = 2_000L
        const val BETWEEN_JOINS_MS = 300_000L
    }
}
