// NEW: Dec 29, 2026 — a Mac session whose process ends while ps reads its environment. The pid is free from then on, so
// the environment ps prints next can be another process's, and the listing must not place the session by it. The
// session is a real process, ended by the stand-in ps between the two reads DarwinPs takes.
package splice.sessions.registry

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.LaunchDoors
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.TestTranscripts
import splice.sessions.http.TranscriptRoots
import splice.storage.process.LaunchOwners
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val PORT = 3096
private const val NOW = 1_789_725_600_000L

// Ends the process and waits until its pid is free. The wait ends when the JVM, its parent, has reaped it.
private const val END_IT = """kill -9 "${'$'}pid"; while kill -0 "${'$'}pid" 2>/dev/null; do :; done"""

class ProcessGoneDuringReadTest {
    @TempDir
    lateinit var tmp: Path

    /** A ps that prints one command line, and the same line with a door's address after it when asked for the
     *  environment, once [before] has run. The pid is its last argument, as DarwinPs passes it. */
    private fun ps(before: String): String {
        val script = """
            |#!/bin/sh
            |for pid; do :; done
            |if [ "${'$'}1" = "-E" ]; then
            |  $before
            |  echo "claude ANTHROPIC_BASE_URL=http://127.0.0.1:$PORT/door"
            |else
            |  echo "claude"
            |fi
            |
        """.trimMargin()
        val file = Files.writeString(tmp.resolve("ps"), script)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        return file.toString()
    }

    /** The listing as the control server mounts it, over a Mac whose ps is [ps]. */
    private fun ApplicationTestBuilder.serve(ps: String) {
        val owners = LaunchOwners(tmp.resolve("state"))
        val environment = ProcessEnvironment(tmp.resolve("no-proc"), owners, DarwinPs(here = true, program = ps))
        val doors = LaunchDoors(emptyMap(), PORT)
        val registry = SessionRegistry(
            tmp.resolve("sessions"),
            RouteOfPid { pid -> environment.route(pid, doors) { null } },
            clock = { NOW },
        )
        val routes = SessionsRoutes(registry, TestTranscripts(), TranscriptRoots(vanilla = tmp.resolve(".claude")))
        application { routing { get("/api/sessions") { call.respondText(routes.sessionsJson()) } } }
    }

    private suspend fun ApplicationTestBuilder.placed(): String {
        val body = Json.parseToJsonElement(client.get("/api/sessions").bodyAsText()).jsonObject
        return body.getValue("sessions").jsonArray.single().jsonObject.getValue("route").jsonPrimitive.content
    }

    /** What the listing says of a running session read through a ps that runs [before] ahead of its environment. */
    private fun listedRoute(before: String): String {
        val session = ProcessBuilder("sleep", "600").start()
        var route = ""
        try {
            val file = Files.createDirectories(tmp.resolve("sessions")).resolve("${session.pid()}.json")
            Files.writeString(file, """{"pid":${session.pid()},"sessionId":"s-1","updatedAt":$NOW}""")
            testApplication {
                serve(ps(before))
                route = placed()
            }
        } finally {
            session.destroyForcibly()
        }
        return route
    }

    @Test
    fun `a session that keeps running is placed by the environment ps read`() {
        assertEquals("door", listedRoute(before = ":"))
    }

    @Test
    fun `a session whose process ended between the reads is not placed by what ps printed after`() {
        assertEquals("unknown", listedRoute(before = END_IT))
    }
}
