// A slot with an account has the session a start mints pinned to it before the terminal opens. A start that comes to
// nothing leaves no pin behind: that session never runs, and the daemon keeps every pin it is given.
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

/** The pins the heads' pools hold: the session each is for, by its head and account. */
private class PoolPins : AccountPins {
    val held = mutableMapOf<Pair<String, String>, String>()

    /** What happens elsewhere once the pin is made, before the slot is bound. */
    var onPinned: () -> Unit = {}

    override fun pin(head: String, label: String, session: String): Boolean {
        held[head to session] = label
        onPinned()
        return true
    }

    override fun unpin(head: String, session: String) {
        held.remove(head to session)
    }
}

class TeamStartPinTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val terminal = FakeTerminal()
    private val panes = FakePanes()
    private val pins = PoolPins()

    private val team by lazy {
        rig.store.upsert(
            Team(
                name = "atlas",
                repo = rig.repo.toString(),
                slots = listOf(TeamSlot(id = "b1", role = "builder", head = "codex", account = "Primary")),
            ),
        ).id
    }

    private fun bound() = rig.store.team(team)?.slots?.single()?.session

    private fun ApplicationTestBuilder.serve() {
        val starts = TeamStart(
            teams = TeamSource { rig.store },
            drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) }),
            commands = StartCommands { StartCommand.Ready(listOf("claudex")) },
            pins = pins,
            arrival = SessionArrival { _, _ -> false },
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

    @Test
    fun `a start whose terminal does not open leaves no pin`() = testApplication {
        serve()
        terminal.openFails = true

        val reply = start()

        assertEquals(HttpStatusCode.BadGateway, reply.status, reply.bodyAsText())
        assertEquals(emptyMap<Any, Any>(), pins.held)
    }

    @Test
    fun `a start that loses its slot to another binding leaves no pin, and the binding stays`() = testApplication {
        serve()
        pins.onPinned = { rig.store.bind(team, mapOf("b1" to LEAD)) }

        val reply = start()

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertEquals(LEAD, bound())
        assertEquals(emptyMap<Any, Any>(), pins.held)
    }

    @Test
    fun `a member that never registers leaves no pin`() = testApplication {
        serve()

        val reply = start()

        assertEquals(HttpStatusCode.GatewayTimeout, reply.status, reply.bodyAsText())
        assertEquals(emptyMap<Any, Any>(), pins.held)
    }

    @Test
    fun `a member waiting on a question keeps its pin until its terminal closes`() = testApplication {
        serve()
        terminal.screenText = trustScreen

        assertEquals(HttpStatusCode.Accepted, start().status)
        assertEquals(mapOf(("codex" to bound()) to "Primary"), pins.held)

        terminal.live = false
        assertEquals(HttpStatusCode.Conflict, start().status)
        assertEquals(null, bound())
        assertEquals(emptyMap<Any, Any>(), pins.held)
    }
}
