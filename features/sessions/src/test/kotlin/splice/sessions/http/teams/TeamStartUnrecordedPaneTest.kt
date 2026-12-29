// NEW: Dec 29, 2026 — a team member's start whose terminal opened and could not be written to session-panes.json. The
// member would run where splice cannot reach it, so the start ends as one whose terminal would not open does: nothing
// left open, the slot free, and an answer that says why. The route, the team store and the file are the product's; the
// terminal is a stand-in.
package splice.sessions.http.teams

import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.core.session.SessionTerminal
import splice.http.JsonReply
import splice.sessions.http.FakeTerminal
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.registry.RememberedPanes
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private const val SLOT = "b1"
private const val PANES_FILE = "session-panes.json"
private const val UNPARSED = "{ not json"

class TeamStartUnrecordedPaneTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val opened = FakeTerminal()

    /** The start route as the control server mounts it, over a record of terminals that does not parse. A failure the
     *  start does not answer is a 500 with no body, as the server's engine answers one. */
    private fun ApplicationTestBuilder.serve(terminal: SessionTerminal) {
        val state = Files.createDirectories(tmp.resolve("daemon"))
        Files.writeString(state.resolve(PANES_FILE), UNPARSED)
        val panes = RememberedPanes(state)
        val starts = TeamStart(
            teams = TeamSource { rig.store },
            drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) }),
            commands = StartCommands { StartCommand.Ready(listOf("claudex")) },
            pins = AccountPins { _, _, _ -> true },
            arrival = SessionArrival { _, _ -> true },
            registry = rig.registry,
            home = tmp.resolve("home"),
        )
        application {
            routing {
                post("/api/teams/{id}/slots/{slot}/start") {
                    val reply = try {
                        starts.start(call.parameters["id"].orEmpty(), call.parameters["slot"].orEmpty())
                    } catch (failure: IllegalArgumentException) {
                        call.application.environment.log.error("the start failed", failure)
                        JsonReply(HttpStatusCode.InternalServerError, "")
                    }
                    reply.send(call)
                }
            }
        }
    }

    private fun startPath(): String {
        val slots = listOf(TeamSlot(id = SLOT, role = "builder", head = "codex"))
        val team = rig.store.upsert(Team(name = "atlas", goal = "ship", repo = rig.repo.toString(), slots = slots))
        return "/api/teams/${team.id}/slots/$SLOT/start"
    }

    private fun bound(): String? = rig.store.teams().single().slots.single().session

    private fun error(body: String): String = rig.json(body).getValue("error").jsonPrimitive.content

    @Test
    fun `a start whose terminal cannot be recorded closes it, frees the slot and names the file`() = testApplication {
        serve(opened)

        val reply = client.post(startPath())

        val pane = SessionPane("%" + opened.opened.single().session)
        assertEquals(listOf(pane), opened.closed, "the terminal it opened is closed")
        assertNull(bound(), "the slot is open again")
        assertEquals(HttpStatusCode.BadGateway, reply.status)
        assertTrue(PANES_FILE in error(reply.bodyAsText()), reply.bodyAsText())
    }

    @Test
    fun `a start whose unrecorded terminal will not close either says so and still frees the slot`() = testApplication {
        val stuck = object : SessionTerminal by opened {
            override fun close(pane: SessionPane): Unit = throw IOException("no server is running")
        }
        serve(stuck)

        val reply = client.post(startPath())

        assertNull(bound(), "the slot is open again")
        assertEquals(HttpStatusCode.BadGateway, reply.status)
        val said = error(reply.bodyAsText())
        assertTrue(PANES_FILE in said, said)
        assertTrue("would not close: no server is running" in said, said)
    }
}
