// NEW: Dec 29, 2026 — the team routes over HTTP after another program replaced teams.json with one that does not
// parse, its modification time kept as a copy or a sync tool keeps it. A write refuses and leaves that file alone.
package splice.sessions.teams

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.SentTexts
import splice.sessions.http.ActivitySource
import splice.sessions.http.teams.SentTextSource
import splice.sessions.http.teams.TeamSource
import splice.sessions.http.teams.TeamsRoutes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime

class TeamFileReplacedTest {
    @TempDir
    lateinit var tmp: Path

    private val file by lazy { tmp.resolve("teams.json") }

    /** The three routes as the control server mounts them. */
    private fun ApplicationTestBuilder.serve() {
        val store = TeamStore(file)
        val routes = TeamsRoutes(
            teams = TeamSource { store },
            heads = emptyMap(),
            registry = null,
            activity = ActivitySource { null },
            texts = SentTextSource { _, _, ids -> SentTexts(null, emptyMap(), ids) },
        )
        application {
            routing {
                get("/api/teams") { routes.list().send(call) }
                put("/api/teams") {
                    routes.create(call.receiveText(), call.request.headers["Idempotency-Key"]).send(call)
                }
                post("/api/teams/{id}/archive") { routes.archive(call.parameters["id"].orEmpty()).send(call) }
            }
        }
    }

    /** A team made over HTTP, by its id. */
    private suspend fun ApplicationTestBuilder.made(): String {
        val reply = client.put("/api/teams") {
            header("Idempotency-Key", "k-1")
            setBody("""{"name":"atlas","slots":[{"id":"lead","role":"orchestrator","head":"claude"}]}""")
        }
        assertEquals(HttpStatusCode.Created, reply.status, reply.bodyAsText())
        return Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content
    }

    private suspend fun assertUnreadable(status: HttpStatusCode, reply: HttpResponse) {
        assertEquals(status, reply.status, reply.bodyAsText())
        val said = Json.parseToJsonElement(reply.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content
        assertEquals("$file does not parse; fix or move it first", said)
    }

    @Test
    fun `a write leaves a file replaced within the same millisecond alone and says it does not parse`() =
        testApplication {
            serve()
            val id = made()
            val written = Files.getLastModifiedTime(file).toMillis()
            val replacement = Files.writeString(tmp.resolve("synced.json"), "{ half a file")
            Files.setLastModifiedTime(replacement, FileTime.fromMillis(written))
            Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)

            assertUnreadable(HttpStatusCode.BadRequest, client.post("/api/teams/$id/archive"))
            assertEquals("{ half a file", Files.readString(file), "his file is untouched")
            assertUnreadable(HttpStatusCode.InternalServerError, client.get("/api/teams"))
        }

    @Test
    fun `a file that went away and came back is read again, however alike it looks from outside`() = testApplication {
        serve()
        val id = made()
        val modified = Files.getLastModifiedTime(file)
        val aside = Files.move(file, tmp.resolve("aside.json"))
        assertEquals("""{"teams":[]}""", client.get("/api/teams").bodyAsText())
        val garbled = "?".repeat(Files.size(aside).toInt())
        Files.writeString(aside, garbled)
        Files.setLastModifiedTime(aside, modified)
        Files.move(aside, file)

        assertUnreadable(HttpStatusCode.BadRequest, client.post("/api/teams/$id/archive"))
        assertEquals(garbled, Files.readString(file), "his file is untouched")
    }
}
