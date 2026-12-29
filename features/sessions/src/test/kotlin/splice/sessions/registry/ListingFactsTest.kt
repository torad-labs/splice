// NEW: Dec 29, 2026 — what GET /api/sessions says of a session when the files it is read from are late, doubled or
// wrong: a tool callback that comes after its process was gone, two processes registered for one session, a record under
// another session's name, a launch address that only starts like a local head's, a folder that cannot be reached.
package splice.sessions.registry

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.ForegroundToolCall
import splice.core.client.ForegroundToolPhase
import splice.core.perf.HistoryWindow
import splice.core.perf.KeptHistory
import splice.core.topology.LaunchDoors
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.TestTranscripts
import splice.sessions.http.TranscriptRoots
import splice.storage.process.LaunchOwners
import splice.storage.process.LaunchProcess
import splice.storage.process.LaunchProcessIdentity
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

private const val NOW = 1_789_725_600_000L
private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val HEAD_PORT = 3101
private const val CONTROL_PORT = 3096

class ListingFactsTest {
    @TempDir
    lateinit var tmp: Path

    private val alive = mutableSetOf<Long>()

    private fun registered(pid: Long, session: String, fields: String) {
        val file = Files.createDirectories(tmp.resolve("sessions")).resolve("$pid.json")
        Files.writeString(file, """{"pid":$pid,"sessionId":"$session",$fields}""")
        alive += pid
    }

    /** The session's client is gone, and Claude Code deleted its registration. */
    private fun removed(pid: Long) {
        Files.delete(tmp.resolve("sessions/$pid.json"))
        alive -= pid
    }

    private fun registry(
        routeOf: RouteOfPid = RouteOfPid { SessionRoute.Unknown },
        foreground: ForegroundTools? = null,
        dir: Path = tmp.resolve("sessions"),
    ) = SessionRegistry(dir, routeOf, pidAlive = { it in alive }, clock = { NOW }, foreground = foreground)

    /** [source] with the sessions splice recorded, as the daemon lists them. */
    private fun recorded(source: SessionSource) = RecordedSessions(
        source,
        SeenSessions(tmp.resolve(SEEN_SESSIONS_DIR), KeptHistory { HistoryWindow(days = null) }) { NOW },
    )

    /** The listing as the control server mounts it. */
    private fun ApplicationTestBuilder.serve(source: SessionSource) {
        val routes = SessionsRoutes(source, TestTranscripts(), TranscriptRoots(vanilla = tmp.resolve(".claude")))
        application { routing { get("/api/sessions") { call.respondText(routes.sessionsJson()) } } }
    }

    private suspend fun ApplicationTestBuilder.listing(): JsonObject =
        Json.parseToJsonElement(client.get("/api/sessions").bodyAsText()).jsonObject

    private fun rows(listing: JsonObject): List<JsonObject> =
        listing.getValue("sessions").jsonArray.map { it.jsonObject }

    private fun text(row: JsonObject, key: String): String = row.getValue(key).jsonPrimitive.content

    @Test
    fun `a tool callback that arrives after its process was listed as gone does not make the resumed session live`() =
        testApplication {
            val tools = ForegroundTools(clock = { NOW })
            serve(registry(foreground = tools))
            val busy = """"status":"busy","updatedAt":${NOW - 12 * HOUR}"""
            registered(10, "s-1", busy)
            alive -= 10L
            assertEquals("gone", text(rows(listing()).single(), "availability"))

            tools.record(ForegroundToolCall("s-1", "late-tool", ForegroundToolPhase.START, "old-launch"))
            removed(10)
            registered(11, "s-1", busy)
            assertEquals("stale", text(rows(listing()).single(), "availability"))

            tools.opened("s-1", listOf("new-tool"))
            assertEquals("live", text(rows(listing()).single(), "availability"), "a turn of its own is heard")
        }

    @Test
    fun `a session registered by two processes is kept as the later one left it`() = testApplication {
        serve(recorded(registry()))
        registered(11, "s-1", """"name":"later","updatedAt":${NOW - MINUTE}""")
        registered(12, "s-1", """"name":"earlier","updatedAt":${NOW - 2 * HOUR}""")
        assertEquals(1, rows(listing()).size)
        removed(11)
        removed(12)

        val ended = rows(listing()).single()

        assertEquals("gone", text(ended, "availability"))
        assertEquals((NOW - MINUTE).toString(), text(ended, "updated_at"))
        assertEquals("later", text(ended, "name"))
    }

    @Test
    fun `a record that names another session than its file places neither`() = testApplication {
        val seen = Files.createDirectories(tmp.resolve(SEEN_SESSIONS_DIR))
        Files.writeString(seen.resolve("s-1.json"), """{"session_id":"s-2","head":"codex","last_activity_ms":$NOW}""")
        serve(recorded(registry()))
        registered(11, "s-1", """"updatedAt":$NOW""")

        val row = rows(listing()).single()

        assertEquals("s-1", text(row, "session_id"))
        assertEquals("unknown head", text(row, "head"))
    }

    @Test
    fun `a launch address is a local head's only when its host is this machine and its port is whole`() =
        testApplication {
            val born = LaunchProcess(Instant.parse("2026-01-01T00:00:00Z"))
            val owners = LaunchOwners(tmp.resolve("state"), LaunchProcessIdentity { born })
            val environment = ProcessEnvironment(tmp.resolve("proc"), owners, DarwinPs(here = false))
            val doors = LaunchDoors(emptyMap(), CONTROL_PORT)
            val route = RouteOfPid { pid ->
                environment.route(pid, doors) { port -> "claudex".takeIf { port == HEAD_PORT } }
            }
            serve(registry(route))
            val addresses = mapOf(
                21L to "http://127.0.0.1:$HEAD_PORT",
                22L to "http://127.0.0.1:$HEAD_PORT/v1",
                23L to "http://127.0.0.1:$HEAD_PORT@example.invalid",
                24L to "http://127.0.0.1:${HEAD_PORT}x",
            )
            for ((pid, address) in addresses) {
                owners.write(pid, "claudex", address, "session", "other")
                registered(pid, "s-$pid", """"updatedAt":$NOW""")
            }

            val heads = rows(listing()).associate { text(it, "session_id") to text(it, "head") }

            val expected = mapOf(
                "s-21" to "claudex",
                "s-22" to "claudex",
                "s-23" to "unknown head",
                "s-24" to "unknown head",
            )
            assertEquals(expected, heads)
        }

    @Test
    fun `a sessions folder that cannot be reached is an error, and one that is not there is no sessions`() =
        testApplication {
            val loop = tmp.resolve("loop")
            Files.createSymbolicLink(loop, loop)
            val unreachable = SessionsRoutes(registry(dir = loop.resolve("sessions")), TestTranscripts())
            val missing = SessionsRoutes(registry(dir = tmp.resolve("never")), TestTranscripts())
            application {
                routing {
                    get("/unreachable") { call.respondText(unreachable.sessionsJson()) }
                    get("/missing") { call.respondText(missing.sessionsJson()) }
                }
            }

            val said = Json.parseToJsonElement(client.get("/unreachable").bodyAsText()).jsonObject
            val quiet = Json.parseToJsonElement(client.get("/missing").bodyAsText()).jsonObject

            assertTrue(rows(said).isEmpty() && rows(quiet).isEmpty())
            assertTrue(loop.toString() in said["error"].toString(), "names the folder: $said")
            assertEquals(null, quiet["error"])
        }
}
