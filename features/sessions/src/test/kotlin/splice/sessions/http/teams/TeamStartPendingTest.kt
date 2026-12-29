// A member stopped at a question before it registered, started again once the question has gone: the start waits on the
// terminal it already opened, and when nothing registers there the slot is open again, not held by a session that
// never ran.
package splice.sessions.http.teams

import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.LEAD
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.prompt.trustScreen
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import java.nio.file.Path

class TeamStartPendingTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val terminal = FakeTerminal()
    private val panes = FakePanes()

    /** What happens elsewhere while a start waits for its member, which never registers. */
    private var meanwhile: () -> Unit = {}

    private val team by lazy {
        rig.store.upsert(
            Team(
                name = "atlas",
                repo = rig.repo.toString(),
                slots = listOf(TeamSlot(id = "b1", role = "builder", head = "codex")),
            ),
        ).id
    }

    private fun bound() = rig.store.team(team)?.slots?.single()?.session

    private fun ApplicationTestBuilder.serve() {
        val starts = TeamStart(
            teams = TeamSource { rig.store },
            drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) }),
            commands = StartCommands { StartCommand.Ready(listOf("claudex")) },
            pins = AccountPins { _, _, _ -> true },
            arrival = SessionArrival { _, _ ->
                meanwhile()
                false
            },
            registry = rig.registry,
            home = tmp.resolve("home"),
        )
        application {
            routing {
                post("/api/teams/{id}/slots/{slot}/start") {
                    starts.start(call.parameters["id"].orEmpty(), call.parameters["slot"].orEmpty()).send(call)
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.start(): HttpResponse = client.post("/api/teams/$team/slots/b1/start")

    /** A first start that stopped at the folder trust question, which he has answered since. */
    private suspend fun ApplicationTestBuilder.answeredQuestion() {
        terminal.screenText = trustScreen
        assertEquals(HttpStatusCode.Accepted, start().status)
        assertNotNull(bound(), "the slot is held while the question waits")
        terminal.screenText = ""
    }

    @Test
    fun `a member that never registers after its question opens the slot again`() = testApplication {
        serve()
        answeredQuestion()

        val reply = start()

        assertEquals(HttpStatusCode.GatewayTimeout, reply.status, reply.bodyAsText())
        assertNull(bound(), "the session never ran, so it holds nothing")
        assertEquals(terminal.opened.map { panes.paneFor(it.session) }, listOf(null), "its terminal is let go")
    }

    @Test
    fun `a binding made while the second start waited is kept`() = testApplication {
        serve()
        answeredQuestion()
        meanwhile = { rig.store.bind(team, mapOf("b1" to LEAD)) }

        val reply = start()

        assertEquals(HttpStatusCode.GatewayTimeout, reply.status, reply.bodyAsText())
        assertEquals(LEAD, bound())
    }
}
