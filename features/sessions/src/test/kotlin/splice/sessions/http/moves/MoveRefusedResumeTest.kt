// A Continue on whose old client has ended when the terminal refuses the command that resumes it, posted as the page
// posts it: the session goes on where it was, or the answer carries the line that resumes it.
package splice.sessions.http.moves

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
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
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.http.teams.TerminalSource
import splice.sessions.registry.SessionRecord
import java.io.IOException
import java.nio.file.Path

/** A terminal that answers with a failure when it is given a command in [refuses], as tmux does past its deadline: the
 *  line it was sent has reached the shell all the same. */
private class RefusingTerminal(private val taken: FakeTerminal) : SessionTerminal by taken {
    var refuses = setOf("claude-codex")

    override fun send(pane: SessionPane, text: String) {
        taken.send(pane, text)
        if (text.substringBefore(' ') in refuses) throw IOException("tmux send-keys did not answer within 5000 ms")
    }

    override fun open(sessionId: String, command: List<String>, directory: String, beside: SessionPane?): SessionPane {
        if (command.first() in refuses) throw IOException("tmux new-session refused: no space for new session")
        return taken.open(sessionId, command, directory, beside)
    }
}

class MoveRefusedResumeTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val terminal = FakeTerminal()
    private val refusing = RefusingTerminal(terminal)
    private val panes = FakePanes()
    private val lead = SessionPane("%lead")

    /** Whether the pane closes with its client; else his own shell is left in front. */
    private var closes = false

    /** The commands the session registers on when it is started there. */
    private var startsOn = setOf("claude")

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean {
            terminal.live = !closes
            return true
        }

        override suspend fun stopped(session: String, seconds: Long): Boolean = true

        override suspend fun cameOn(session: String, head: String, seconds: Long): Boolean = head in startsOn
    }

    private val ledger = object : MoveLedger {
        override fun opens(session: String): Boolean = true

        override fun leaving(record: SessionRecord, to: String, model: String?) = Unit

        override fun arrived(session: String, arrivedAs: String) = Unit

        override fun failed(session: String) = Unit

        override fun dropped(session: String) = Unit
    }

    @BeforeEach
    fun `the lead runs in its pane`() = panes.remember(LEAD, lead)

    private suspend fun ApplicationTestBuilder.move(): HttpResponse {
        val moves = SessionContinue(
            drive = SessionDrive(TerminalSource { SessionDriver(refusing, panes) }),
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
        return client.post("/api/sessions/$LEAD/continue") { setBody("""{"head": "codex"}""") }
    }

    /** A 502 that says the terminal refused, whether the session went [back], and the line that resumes it. */
    private suspend fun assertRefused(reply: HttpResponse, back: Boolean) {
        assertEquals(HttpStatusCode.BadGateway, reply.status, reply.bodyAsText())
        val body = rig.json(reply.bodyAsText()).mapValues { it.value.jsonPrimitive.content }
        val where = if (back) "so it went on where it was, on claude" else "and it could not be resumed on claude"
        val error = body.getValue("error")
        assertTrue(error.startsWith("the terminal did not take it: ") && error.endsWith(", $where"), error)
        assertEquals("refused", body["reason"])
        assertEquals("false" to "$back", body["moved"] to body["back"])
        assertEquals("cd ${rig.repo} && claude-claude -r $LEAD", body["resume"])
    }

    @Test
    fun `a resume his shell did not take is interrupted there, and the session goes on where it was`() =
        testApplication {
            val reply = move()

            assertRefused(reply, back = true)
            assertEquals(
                listOf("/exit", "claude-codex -r $LEAD", "claude-claude -r $LEAD"),
                terminal.sent.map { it.second },
            )
            assertEquals(listOf(lead to SessionKey.INTERRUPT), terminal.pressed, "it cannot come up later beside it")
        }

    @Test
    fun `a resume that comes up after its send failed is the move, and is not started twice`() = testApplication {
        startsOn = setOf("claude", "codex")

        val reply = move()

        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        assertEquals(listOf("/exit", "claude-codex -r $LEAD"), terminal.sent.map { it.second })
        assertTrue(terminal.pressed.isEmpty(), "nothing is typed into the client that came up")
    }

    @Test
    fun `a new terminal that will not open gives the session back in one on the command it left`() = testApplication {
        closes = true

        val reply = move()

        assertRefused(reply, back = true)
        assertEquals(listOf(listOf("claude-claude", "-r", LEAD)), terminal.opened.map { it.command })
        assertEquals(listOf<SessionPane?>(lead), terminal.besides, "among the terminals it ran in")
        assertEquals(SessionPane("%$LEAD"), panes.paneFor(LEAD))
    }

    @Test
    fun `when no terminal opens at all the answer carries the line that resumes the session`() = testApplication {
        closes = true
        refusing.refuses = setOf("claude-codex", "claude-claude")

        val reply = move()

        assertRefused(reply, back = false)
        assertTrue(terminal.opened.isEmpty())
    }
}
