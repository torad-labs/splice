// NEW: Dec 29, 2026 — the manager's start, and a Continue on that opens a new terminal, whose terminal opened and could
// not be written to session-panes.json. splice could not reach that session after a restart, so the terminal is closed
// again and the answer says why, in the shape each route refuses in. The routes, the registry and the file are the
// product's; the terminal is a stand-in.
package splice.sessions.registry

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.core.session.SessionTerminal
import splice.http.JsonReply
import splice.sessions.http.AT
import splice.sessions.http.FakeTerminal
import splice.sessions.http.SessionDrive
import splice.sessions.http.TranscriptRoots
import splice.sessions.http.moves.MoveLedger
import splice.sessions.http.moves.SessionContinue
import splice.sessions.http.moves.SessionHandover
import splice.sessions.http.teams.SessionArrival
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.http.teams.TerminalSource
import splice.sessions.manager.ManagerDrive
import splice.sessions.manager.ManagerFolder
import splice.sessions.manager.ManagerHeadChoice
import splice.sessions.manager.ManagerHeads
import splice.sessions.manager.ManagerPointerStore
import splice.sessions.manager.ManagerSession
import splice.sessions.manager.ManagerTranscripts
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

private const val PANES_FILE = "session-panes.json"
private const val ENDED = "e5e5e5e5-0000-4000-8000-000000000005"
private const val RUNNING = "f6f6f6f6-0000-4000-8000-000000000006"

class UnrecordedTerminalTest {
    @TempDir
    lateinit var tmp: Path

    private val opened = FakeTerminal()
    private val state by lazy { Files.createDirectories(tmp.resolve("state")) }
    private val sessions by lazy { Files.createDirectories(tmp.resolve("sessions")) }
    private val pointers by lazy { ManagerPointerStore(state) }

    private val panes by lazy { RememberedPanes(state) }

    /** The pids whose client runs. */
    private val alive = mutableSetOf<Long>()

    private val registry by lazy {
        SessionRegistry(sessions, { SessionRoute.Head("claude") }, pidAlive = { it in alive }, clock = { AT })
    }

    /** What happens as a client a move ends leaves its terminal. */
    private var onLeft: () -> Unit = {}

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean {
            onLeft()
            return true
        }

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

    /** From here on the record of terminals does not parse, under a time that says it changed. */
    private fun breakRecord() {
        val file = Files.writeString(state.resolve(PANES_FILE), "{ not json")
        Files.setLastModifiedTime(file, FileTime.fromMillis(AT))
    }

    private fun drive(terminal: SessionTerminal) = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })

    private fun registered(pid: Long, session: String) {
        val row = """{"pid":$pid,"sessionId":"$session","cwd":"$tmp","updatedAt":$AT}"""
        Files.writeString(sessions.resolve("$pid.json"), row)
    }

    private fun manager(terminal: SessionTerminal): ManagerSession {
        val home = object : ManagerFolder {
            override fun folder(): Path = tmp.resolve("manager")

            override fun ensure(): Path = Files.createDirectories(folder())
        }
        val transcripts = ManagerTranscripts(TranscriptRoots(vanilla = tmp.resolve("claude")), "projects", ".jsonl")
        return ManagerSession(
            home,
            pointers,
            ManagerHeads { listOf(ManagerHeadChoice("claude", "Claude", ready = true, why = null, whyCode = null)) },
            ManagerDrive(
                drive = drive(terminal),
                commands = StartCommands { StartCommand.Ready(listOf("claude-splice")) },
                arrival = SessionArrival { _, _ -> true },
                registry = registry,
                transcripts = transcripts,
            ),
        )
    }

    private fun moves(terminal: SessionTerminal) = SessionContinue(
        drive = drive(terminal),
        commands = StartCommands { head -> StartCommand.Ready(listOf("claude-$head")) },
        handover = handover,
        registry = registry,
        home = tmp.resolve("home"),
        ledger = ledger,
    )

    /** The answer of a route, sent. A failure the route does not answer is a 500 with no body, as the server's engine
     *  answers one. */
    private suspend fun RoutingContext.answer(route: suspend (String) -> JsonReply) {
        val reply = try {
            route(call.receiveText())
        } catch (failure: IllegalArgumentException) {
            call.application.environment.log.error("the route failed", failure)
            JsonReply(HttpStatusCode.InternalServerError, "")
        }
        reply.send(call)
    }

    private suspend fun ApplicationTestBuilder.continueOn(session: String, terminal: SessionTerminal): HttpResponse {
        val moves = moves(terminal)
        application {
            routing {
                post("/api/sessions/{id}/continue") {
                    answer { body -> moves.moveJson(call.parameters["id"].orEmpty(), body) }
                }
            }
        }
        return client.post("/api/sessions/$session/continue") { setBody("""{"head": "codex"}""") }
    }

    private suspend fun ApplicationTestBuilder.startManager(terminal: SessionTerminal): HttpResponse {
        breakRecord()
        val manager = manager(terminal)
        application { routing { post("/api/manager/start") { answer(manager::startJson) } } }
        return client.post("/api/manager/start") { setBody("""{"head": "claude"}""") }
    }

    private suspend fun field(reply: HttpResponse, key: String): String =
        Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue(key).jsonPrimitive.content

    /** The one terminal the route opened is closed again. */
    private fun assertClosed() {
        assertEquals(listOf(SessionPane("%" + opened.opened.single().session)), opened.closed)
    }

    @Test
    fun `a manager whose terminal cannot be recorded is not left running in it`() = testApplication {
        val reply = startManager(opened)

        assertClosed()
        assertEquals(HttpStatusCode.Conflict, reply.status)
        assertEquals("launch_failed", field(reply, "reason"))
        assertTrue(PANES_FILE in field(reply, "error"), reply.bodyAsText())
        assertNull(pointers.read()?.sessionId, "no manager is remembered")
    }

    @Test
    fun `the answer says when the unrecorded terminal would not close either`() = testApplication {
        val stuck = object : SessionTerminal by opened {
            override fun close(pane: SessionPane): Unit = throw IOException("no server is running")
        }

        val reply = startManager(stuck)

        assertEquals(HttpStatusCode.Conflict, reply.status)
        val said = field(reply, "error")
        assertTrue(PANES_FILE in said && "would not close" in said, said)
    }

    @Test
    fun `an ended session continued in a terminal that cannot be recorded is not left running in it`() =
        testApplication {
            breakRecord()
            registered(5, ENDED)

            val reply = continueOn(ENDED, opened)

            assertClosed()
            assertEquals(HttpStatusCode.BadGateway, reply.status)
            assertEquals("refused", field(reply, "reason"))
            assertTrue(PANES_FILE in field(reply, "error"), reply.bodyAsText())
        }

    @Test
    fun `a running session moved while its record breaks leaves neither terminal open and says how to resume it`() =
        testApplication {
            // each terminal it opens is another pane, as a real one's is
            val numbered = object : SessionTerminal by opened {
                override fun open(
                    sessionId: String,
                    command: List<String>,
                    directory: String,
                    beside: SessionPane?,
                ): SessionPane {
                    val pane = opened.open(sessionId, command, directory, beside)
                    return SessionPane(pane.id + "-" + opened.opened.size)
                }
            }
            registered(6, RUNNING)
            alive += 6L
            panes.remember(RUNNING, SessionPane("%running"))
            onLeft = {
                opened.live = false
                breakRecord()
            }

            val reply = continueOn(RUNNING, numbered)

            assertEquals(listOf("claude-codex", "claude-claude"), opened.opened.map { it.command.first() })
            val both = listOf(SessionPane("%$RUNNING-1"), SessionPane("%$RUNNING-2"))
            assertEquals(both, opened.closed, "the move's terminal and the one it went back in are closed")
            assertEquals(HttpStatusCode.BadGateway, reply.status)
            assertEquals("refused", field(reply, "reason"))
            assertEquals("false", field(reply, "back"))
            assertTrue(PANES_FILE in field(reply, "error"), reply.bodyAsText())
            assertEquals("cd $tmp && claude-claude -r $RUNNING", field(reply, "resume"))
        }
}
