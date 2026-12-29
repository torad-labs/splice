// NEW: Dec 29, 2026 — the console's say, End and End all over HTTP, posted with "true" in quotes where the page sends
// true. Quoted text is not his say-so: unsent words stay in the prompt, a turn in flight is not cut, and a team
// member that would lose something is listed, not ended.
package splice.sessions.end

import io.ktor.client.request.post
import io.ktor.client.request.setBody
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.sessions.http.BUILDER
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.LEAD
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.http.moves.SessionHandover
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.TeamSource
import splice.sessions.http.teams.TerminalSource
import java.nio.file.Files
import java.nio.file.Path

class QuotedConfirmTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val terminal = FakeTerminal()
    private val panes = FakePanes()
    private val leadPane = SessionPane("%lead")
    private val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean = true

        override suspend fun stopped(session: String, seconds: Long): Boolean = true

        override suspend fun cameOn(session: String, head: String, seconds: Long): Boolean = true
    }

    /** The three routes as the control server mounts them: the id from the path, the body as it was posted. */
    private fun ApplicationTestBuilder.serve() {
        val ends = SessionEnd(drive, handover, rig.registry)
        val endAll = TeamEnd(TeamSource { rig.store }, ends)
        application {
            routing {
                post("/api/sessions/{id}/say") {
                    drive.sayJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
                post("/api/sessions/{id}/end") {
                    ends.endJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
                post("/api/teams/{id}/end") {
                    endAll.endJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
            }
        }
    }

    /** A client's registry file reports a turn in flight, as Claude Code writes it. */
    private fun working(pid: Int) {
        val file = tmp.resolve("sessions/$pid.json")
        Files.writeString(file, Files.readString(file).replace("{", """{"status":"busy","""))
    }

    @Test
    fun `a say whose clear is the text true leaves his unsent words in the prompt`() = testApplication {
        serve()
        rig.team()
        panes.remember(LEAD, leadPane)
        terminal.screenText = "────────────── tax-rounding ─\n❯ take your time with it\n──────────────\n"

        val reply = client.post("/api/sessions/$LEAD/say") { setBody("""{"text": "Say hi.", "clear": "true"}""") }

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertEquals("draft", rig.json(reply.bodyAsText())["reason"]?.jsonPrimitive?.content)
        assertTrue(terminal.sent.isEmpty() && terminal.pressed.isEmpty(), "nothing cleared and nothing typed")
    }

    @Test
    fun `an End whose confirm is the text true does not cut the turn in flight`() = testApplication {
        serve()
        working(pid = 1)
        panes.remember(LEAD, leadPane)

        val reply = client.post("/api/sessions/$LEAD/end") { setBody("""{"confirm": "true"}""") }

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertEquals("working", rig.json(reply.bodyAsText())["reason"]?.jsonPrimitive?.content)
        assertTrue(terminal.sent.isEmpty() && terminal.pressed.isEmpty(), "no /exit typed into a working session")
    }

    @Test
    fun `an End all whose confirm is the text true lists the member that would lose its turn`() = testApplication {
        serve()
        val team = rig.team()
        panes.remember(LEAD, leadPane)
        panes.remember(BUILDER, SessionPane("%b1"))
        working(pid = 2)

        val reply = client.post("/api/teams/${team.id}/end") { setBody("""{"confirm": "true"}""") }

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        val listed = rig.json(reply.bodyAsText())
        assertEquals("costs", listed.getValue("reason").jsonPrimitive.content)
        assertEquals(listOf("b1"), rig.column(listed, "members", "slot"))
        assertTrue(terminal.sent.isEmpty(), "no member was ended")
    }
}
