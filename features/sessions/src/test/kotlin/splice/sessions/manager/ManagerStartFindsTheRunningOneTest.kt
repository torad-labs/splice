// NEW: Dec 29, 2026 — the manager's start over HTTP while two sessions are registered in its folder: the one the
// pointer names, silent for hours, and one the person started there himself. A start never opens a second manager.
package splice.sessions.manager

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.sessions.http.AT
import splice.sessions.http.FakePanes
import splice.sessions.http.FakeTerminal
import splice.sessions.http.SessionDrive
import splice.sessions.http.TranscriptRoots
import splice.sessions.http.teams.SessionArrival
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.http.teams.TerminalSource
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path

private const val SILENT = "a7a7a7a7-0000-4000-8000-000000000007"
private const val RUNNING = "b8b8b8b8-0000-4000-8000-000000000008"
private const val TWO_HOURS_MS = 2 * 60 * 60 * 1000L

class ManagerStartFindsTheRunningOneTest {
    @TempDir
    lateinit var tmp: Path

    private val terminal = FakeTerminal().apply { live = false }
    private val panes = FakePanes()
    private val folder by lazy { Files.createDirectories(tmp.resolve("manager")) }
    private val pointers by lazy { ManagerPointerStore(tmp.resolve("state")) }

    @BeforeEach
    fun `two sessions in the folder, the pointer on the silent one`() {
        val dir = Files.createDirectories(tmp.resolve("sessions"))
        val updated = listOf(Triple(1, SILENT, AT - TWO_HOURS_MS), Triple(2, RUNNING, AT))
        for ((pid, id, at) in updated) {
            Files.writeString(
                dir.resolve("$pid.json"),
                """{"pid":$pid,"sessionId":"$id","cwd":"$folder","updatedAt":$at}""",
            )
        }
        pointers.write(ManagerPointer(SILENT, head = "claude", consented = true, since = "2026-12-01T00:00:00Z"))
    }

    /** The start as the control server mounts it. */
    private fun ApplicationTestBuilder.serve() {
        val home = object : ManagerFolder {
            override fun folder(): Path = this@ManagerStartFindsTheRunningOneTest.folder

            override fun ensure(): Path = folder()
        }
        val registry = SessionRegistry(
            sessionsDir = tmp.resolve("sessions"),
            routeOf = { SessionRoute.Head("claude") },
            pidAlive = { true },
            clock = { AT },
        )
        val manager = ManagerSession(
            home,
            pointers,
            ManagerHeads { listOf(ManagerHeadChoice("claude", "Claude", ready = true, why = null, whyCode = null)) },
            ManagerDrive(
                drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) }),
                commands = StartCommands { StartCommand.Ready(listOf("claude-splice")) },
                arrival = SessionArrival { _, _ -> true },
                registry = registry,
                transcripts = ManagerTranscripts(
                    TranscriptRoots(vanilla = tmp.resolve("claude")),
                    "projects",
                    ".jsonl",
                ),
            ),
        )
        application {
            routing { post("/api/manager/start") { manager.startJson(call.receiveText()).send(call) } }
        }
    }

    private suspend fun ApplicationTestBuilder.started(): String? {
        val reply = client.post("/api/manager/start") { setBody("{}") }
        val body = reply.bodyAsText()
        assertEquals(HttpStatusCode.OK, reply.status, body)
        return Json.parseToJsonElement(body).jsonObject["session_id"]?.jsonPrimitive?.content
    }

    @Test
    fun `a manager running in the folder is adopted when the pointer's own terminal is closed`() = testApplication {
        serve()
        panes.remember(SILENT, SessionPane("%silent"))

        assertEquals(RUNNING, started())
        assertEquals(emptyList<List<String>>(), terminal.opened.map { it.command }, "no second manager was opened")
        assertEquals(RUNNING, pointers.read()?.sessionId, "the running one is the manager from now on")
    }

    @Test
    fun `the pointer's session stays the manager while splice cannot tell that its terminal is closed`() =
        testApplication {
            serve()

            assertEquals(SILENT, started())
            assertEquals(emptyList<List<String>>(), terminal.opened.map { it.command })
        }
}
