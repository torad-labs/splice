// NEW: Oct 22, 2026 — End on one idle session whose screen splice cannot read (PR #247 review 2): a capture
// that failed is not an empty prompt, so an End he did not confirm empties nothing and types no `/exit`; his
// confirm ends it. A session with background shells asks before it goes: End says so first, and confirmed, answers
// it. A client stopped at any other question can be answered from the console, never locked as if it were leaving, and
// another End closes that question before it types.
package splice.sessions.end

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionKey
import splice.core.session.SessionPane
import splice.core.session.SessionTerminal
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.LEAD
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.http.moves.SessionHandover
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TerminalSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** What Claude Code's `/exit` stops on while background shells run, in the words of 2.1.358. */
private val backgroundScreen = """
────────────────────────────────────────────────────────────
 Background work is running

 The following will stop when you exit:

 npm run dev

 ❯ 1. Move to background and exit
   2. Exit and stop tasks
   3. Stay
""".trimIndent()

class SessionEndTest {
    @TempDir
    lateinit var tmp: Path

    private val terminal = FakeTerminal()
    private val panes = FakePanes()
    private val pane = SessionPane("%lead")

    /** Whether the client has gone, each time End looks. */
    private var gone: () -> Boolean = { true }

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean = gone()

        override suspend fun stopped(session: String, seconds: Long): Boolean = true

        override suspend fun cameOn(session: String, head: String, seconds: Long): Boolean = true
    }

    @Test
    fun `an End he did not confirm leaves a prompt splice cannot read as it is, and his confirm ends it`() {
        val unread = object : SessionTerminal by terminal {
            override fun screen(pane: SessionPane): String = throw IOException("tmux capture-pane did not answer")
        }
        val drive = SessionDrive(TerminalSource { SessionDriver(unread, panes) })
        val end = SessionEnd(drive, handover, TeamRig(tmp).registry)
        panes.remember(LEAD, pane)

        val asked = runBlocking { end.end(LEAD, confirm = false) }

        assertEquals(HttpStatusCode.Conflict, asked.status, asked.body)
        assertEquals("refused", Json.parseToJsonElement(asked.body).jsonObject["reason"]?.jsonPrimitive?.content)
        assertTrue(asked.body.contains("could not read its screen"), asked.body)
        assertTrue(terminal.sent.isEmpty() && terminal.pressed.isEmpty(), "nothing emptied and no /exit typed")

        val confirmed = runBlocking { end.end(LEAD, confirm = true) }

        assertEquals(HttpStatusCode.OK, confirmed.status, confirmed.body)
        assertEquals(listOf(pane to "/exit"), terminal.sent)
    }

    @Test
    fun `End on a session running background work says so first, and his confirm stops that work and ends it`() {
        val rig = TeamRig(tmp)
        val file = tmp.resolve("sessions/1.json")
        Files.writeString(file, Files.readString(file).replace("{", """{"status":"shell","""))
        val end = SessionEnd(SessionDrive(TerminalSource { SessionDriver(terminal, panes) }), handover, rig.registry)
        panes.remember(LEAD, pane)

        val asked = runBlocking { end.end(LEAD, confirm = false) }

        assertEquals(HttpStatusCode.Conflict, asked.status, asked.body)
        assertEquals("working", rig.json(asked.body)["reason"]?.jsonPrimitive?.content)
        assertTrue(asked.body.contains("background work"), asked.body)
        assertTrue(terminal.sent.isEmpty() && terminal.pressed.isEmpty(), "nothing is typed until he confirms")

        // the client asks once `/exit` has been typed, and goes once the option that stops the work is taken
        gone = {
            terminal.screenText = backgroundScreen
            (pane to SessionKey.CHOICE_2) in terminal.pressed
        }
        val confirmed = runBlocking { end.end(LEAD, confirm = true) }

        assertEquals(HttpStatusCode.OK, confirmed.status, confirmed.body)
        assertEquals(listOf(pane to "/exit"), terminal.sent)
        assertEquals(
            listOf(SessionKey.CLEAR, SessionKey.CHOICE_2),
            terminal.pressed.map { it.second },
            "the option that stops the work, wherever the client draws it",
        )
    }

    @Test
    fun `a client that asks something before it goes can be answered, not refused as leaving`() {
        val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })
        val end = SessionEnd(drive, handover, TeamRig(tmp).registry)
        panes.remember(LEAD, pane)
        gone = { false }

        // still going, with nothing on its screen to answer: nothing more is typed into its terminal
        assertEquals(HttpStatusCode.GatewayTimeout, runBlocking { end.end(LEAD, confirm = true) }.status)
        assertEquals(HttpStatusCode.Conflict, drive.answerJson(LEAD, """{"choice": 2}""").status)

        terminal.screenText = " Send your feedback before you go?\n ❯ 1. Send\n   2. Discard\n"
        assertEquals(HttpStatusCode.GatewayTimeout, runBlocking { end.end(LEAD, confirm = true) }.status)
        assertEquals(listOf(pane to "/exit"), terminal.sent, "the second End waits on the first one's /exit")

        // a third End closes the question before it types, so its Enter never takes the focused answer
        assertEquals(HttpStatusCode.GatewayTimeout, runBlocking { end.end(LEAD, confirm = true) }.status)
        assertEquals(listOf(SessionKey.CLEAR, SessionKey.STOP, SessionKey.CLEAR), terminal.pressed.map { it.second })
        assertEquals(listOf(pane to "/exit", pane to "/exit"), terminal.sent)

        val answered = drive.answerJson(LEAD, """{"choice": 2, "label": "Discard"}""")

        assertEquals(HttpStatusCode.OK, answered.status, answered.body)
        assertEquals(pane to SessionKey.CHOICE_2, terminal.pressed.last())
    }
}
