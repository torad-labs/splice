// NEW: Dec 29, 2026 — a start and an End whose write of session-panes.json fails. The record of which terminal carries
// which session is what a restarted daemon reads, so one that was not written is not used either, and asking again
// writes it. The routes, the team store and the record on disk are the product's; the terminal is a stand-in.
package splice.sessions.registry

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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.SessionPane
import splice.http.JsonReply
import splice.sessions.end.SessionEnd
import splice.sessions.http.FakeTerminal
import splice.sessions.http.LEAD
import splice.sessions.http.SessionDrive
import splice.sessions.http.TeamRig
import splice.sessions.http.moves.SessionHandover
import splice.sessions.http.teams.AccountPins
import splice.sessions.http.teams.SessionArrival
import splice.sessions.http.teams.SessionDriver
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.sessions.http.teams.TeamSource
import splice.sessions.http.teams.TeamStart
import splice.sessions.http.teams.TerminalSource
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions

private const val SLOT = "b1"
private const val UNPARSED = "{ not json"

class RememberedPanesWriteTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val state by lazy { Files.createDirectories(tmp.resolve("daemon")) }
    private val file by lazy { state.resolve("session-panes.json") }
    private val panes by lazy { RememberedPanes(state) }
    private val terminal = FakeTerminal()

    private val handover = object : SessionHandover {
        override suspend fun left(session: String, pid: Long, seconds: Long): Boolean = true

        override suspend fun stopped(session: String, seconds: Long): Boolean = true

        override suspend fun cameOn(session: String, head: String, seconds: Long): Boolean = true
    }

    /** The start, say and End routes as the control server mounts them. A failure no route answers is a 500, as its
     *  engine answers one. */
    private fun ApplicationTestBuilder.serve() {
        val drive = SessionDrive(TerminalSource { SessionDriver(terminal, panes) })
        val ends = SessionEnd(drive, handover, rig.registry)
        val starts = TeamStart(
            teams = TeamSource { rig.store },
            drive = drive,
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
                        JsonReply(HttpStatusCode.InternalServerError, failure.message.orEmpty())
                    }
                    reply.send(call)
                }
                post("/api/sessions/{id}/say") {
                    drive.sayJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call)
                }
                post("/api/sessions/{id}/end") {
                    val reply = try {
                        ends.endJson(call.parameters["id"].orEmpty(), call.receiveText())
                    } catch (failure: IOException) {
                        JsonReply(HttpStatusCode.InternalServerError, failure.message.orEmpty())
                    }
                    reply.send(call)
                }
            }
        }
    }

    private fun onDisk(): Map<String, String> = Json.decodeFromString(Files.readString(file))

    @Test
    fun `a member whose terminal could not be recorded is not typed into, and a start after the repair records it`() =
        testApplication {
            Files.writeString(file, UNPARSED)
            serve()
            val slots = listOf(TeamSlot(id = SLOT, role = "builder", head = "codex"))
            val team = rig.store.upsert(Team(name = "atlas", goal = "ship", repo = rig.repo.toString(), slots = slots))
            val start = "/api/teams/${team.id}/slots/$SLOT/start"

            assertNotEquals(HttpStatusCode.OK, client.post(start).status)
            val unrecorded = terminal.opened.single().session
            val said = client.post("/api/sessions/$unrecorded/say") { setBody("""{"text": "Say hi."}""") }

            assertEquals(HttpStatusCode.Conflict, said.status, said.bodyAsText())
            assertTrue(terminal.sent.isEmpty(), "nothing typed into a terminal splice has no record of")
            assertEquals(UNPARSED, Files.readString(file), "the file it could not read is left as it was")

            Files.writeString(file, "{}")
            Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 1_000L))
            val again = client.post(start)

            assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
            val member = checkNotNull(rig.store.teams().single().slots.single().session)
            assertEquals(mapOf(member to "%$member"), onDisk())
        }

    @Test
    fun `an End whose record could not be written still finds the terminal when asked again, and clears it`() =
        testApplication {
            panes.remember(LEAD, SessionPane("%lead"))
            serve()
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("r-x------"))
            assumeFalse(Files.isWritable(state), "this user writes to every folder")

            val failed = client.post("/api/sessions/$LEAD/end") { setBody("{}") }
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"))

            assertEquals(HttpStatusCode.InternalServerError, failed.status, failed.bodyAsText())
            assertEquals(mapOf(LEAD to "%lead"), onDisk())

            val again = client.post("/api/sessions/$LEAD/end") { setBody("{}") }

            assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
            assertEquals(emptyMap<String, String>(), onDisk())
        }
}
