// NEW: Dec 29, 2026 — the listing over a session whose environment this user may not read, as another user's process
// is: nothing was read, so nothing says splice did not launch it. A user who reads every file has no such session.
package splice.sessions.registry

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.TestTranscripts
import splice.storage.process.LaunchOwners
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_789_725_600_000L

class DeniedEnvironmentTest {
    /** A running session whose process environment is one unrelated variable; the environ file is the answer. */
    private fun session(tmp: Path, pid: Long): Path {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        Files.writeString(sessions.resolve("$pid.json"), """{"pid":$pid,"sessionId":"s-$pid","updatedAt":$NOW}""")
        val process = Files.createDirectories(tmp.resolve("proc/$pid"))
        return Files.writeString(process.resolve("environ"), "HOME=/home/me")
    }

    @Test
    fun `a session whose environment may not be read is unknown, where one that was read is direct`(
        @TempDir tmp: Path,
    ) = testApplication {
        session(tmp, pid = 31)
        val denied = session(tmp, pid = 34)
        Files.setPosixFilePermissions(denied, emptySet())
        assumeFalse(Files.isReadable(denied), "this user reads every file")
        val owners = LaunchOwners(tmp.resolve("state"))
        val environment = ProcessEnvironment(tmp.resolve("proc"), owners, DarwinPs(here = false))
        val registry = SessionRegistry(
            tmp.resolve("sessions"),
            RouteOfPid { pid -> environment.route(pid, null) { null } },
            pidAlive = { true },
            clock = { NOW },
        )
        val routes = SessionsRoutes(registry, TestTranscripts())
        application { routing { get("/api/sessions") { call.respondText(routes.sessionsJson()) } } }

        val listing = Json.parseToJsonElement(client.get("/api/sessions").bodyAsText()).jsonObject

        val placed = listing.getValue("sessions").jsonArray.map { it.jsonObject }.associate { row ->
            row.getValue("session_id").jsonPrimitive.content to row.getValue("route").jsonPrimitive.content
        }
        assertEquals(mapOf("s-31" to "direct", "s-34" to "unknown"), placed)
    }
}
