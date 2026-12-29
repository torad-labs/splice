// A question the client draws on its screen while a Continue on is under way, before its registry file names one: the
// `/exit` a move types ends in Enter, which would take the question's focused answer.
package splice.sessions.http.moves

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.core.session.SessionTerminal
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.LEAD
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.http.teams.TerminalSource
import splice.sessions.registry.SessionRecord
import java.nio.file.Path

private const val MENU = " Send your feedback before you go?\n ❯ 1. Send\n   2. Discard\n"

/** A client idle at its prompt when its screen is first read, that has drawn [MENU] by the next read. */
private class MenuAfterFirstLook(private val typed: FakeTerminal) : SessionTerminal by typed {
    private var drawn = false

    override fun screen(pane: SessionPane): String = typed.screenText.also {
        if (!drawn) typed.screenText = MENU
        drawn = true
    }
}

class MoveScreenQuestionTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val terminal = FakeTerminal()

    /** One terminal for both presses, as the daemon has: the menu is drawn once, not again for each press. */
    private val drawing = MenuAfterFirstLook(terminal)
    private val panes = FakePanes()

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean = true

        override suspend fun stopped(session: String, seconds: Long): Boolean = true

        override suspend fun cameOn(session: String, head: String, seconds: Long): Boolean = true
    }

    private val ledger = object : MoveLedger {
        override fun opens(session: String): Boolean = true

        override fun leaving(record: SessionRecord, to: String, model: String?) = Unit

        override fun arrived(session: String, arrivedAs: String) = Unit

        override fun failed(session: String) = Unit

        override fun dropped(session: String) = Unit
    }

    @Test
    fun `a question drawn after the first look gets no exit typed into it`() = testApplication {
        val moves = SessionContinue(
            drive = SessionDrive(TerminalSource { SessionDriver(drawing, panes) }),
            commands = StartCommands { head -> StartCommand.Ready(listOf("claude-$head")) },
            handover = handover,
            registry = rig.registry,
            home = tmp.resolve("home"),
            ledger = ledger,
        )
        application {
            routing {
                post("/api/sessions/{id}/continue") {
                    moves.moveJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
            }
        }
        panes.remember(LEAD, SessionPane("%lead"))

        val reply = client.post("/api/sessions/$LEAD/continue") { setBody("""{"head": "codex"}""") }

        assertEquals(emptyList<Any>(), terminal.sent, "an Enter there would take its focused answer")
        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertEquals("question", rig.json(reply.bodyAsText())["reason"]?.jsonPrimitive?.content)
        assertEquals(emptyList<Any>(), terminal.opened, "and the session stays where it is")

        // once he has answered it, the same press goes through: his own shell is left in front, and resumes there
        terminal.screenText = ""
        val again = client.post("/api/sessions/$LEAD/continue") { setBody("""{"head": "codex"}""") }
        assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
        assertEquals(listOf("/exit", "claude-codex -r $LEAD"), terminal.sent.map { it.second })
    }
}
