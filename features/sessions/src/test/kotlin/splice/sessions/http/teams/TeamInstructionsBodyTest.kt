// PUT .../instructions as it is posted: only a body that names the instructions changes them, and null or blank clears
// them. A misspelled or empty body is refused, with the saved instructions kept.
package splice.sessions.http.teams

import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.SentTexts
import splice.sessions.http.ActivitySource
import splice.sessions.http.TeamRig
import java.nio.file.Path

class TeamInstructionsBodyTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val team by lazy { rig.team().id }

    private fun saved() = rig.store.team(team)?.slots?.single { it.id == "b1" }?.instructions

    private fun ApplicationTestBuilder.serve() {
        val teams = TeamsRoutes(
            teams = TeamSource { rig.store },
            heads = emptyMap(),
            registry = rig.registry,
            activity = ActivitySource { rig.stores },
            texts = SentTextSource { _, _, ids -> SentTexts(null, emptyMap(), ids) },
        )
        application {
            routing {
                put("/api/teams/{id}/slots/{slot}/instructions") {
                    val slot = call.parameters["slot"].orEmpty()
                    teams.instruct(call.parameters["id"].orEmpty(), slot, call.receiveText()).send(call)
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.instruct(body: String): HttpResponse =
        client.put("/api/teams/$team/slots/b1/instructions") { setBody(body) }

    @Test
    fun `a body that names no instructions is refused and the saved ones stay`() = testApplication {
        serve()
        assertEquals(HttpStatusCode.OK, instruct("""{"instructions": "be terse"}""").status)

        for (body in listOf("{}", """{"instruction": "be thorough"}""")) {
            val reply = instruct(body)
            assertEquals("be terse", saved(), "after $body")
            assertEquals(HttpStatusCode.BadRequest, reply.status, reply.bodyAsText())
            val error = rig.json(reply.bodyAsText()).getValue("error").jsonPrimitive.content
            assertTrue("'instructions' is required" in error, error)
        }
    }

    @Test
    fun `null and blank instructions clear the saved ones`() = testApplication {
        serve()
        for (cleared in listOf("null", "\"  \"")) {
            instruct("""{"instructions": "be terse"}""")
            assertEquals("be terse", saved())
            assertEquals(HttpStatusCode.OK, instruct("""{"instructions": $cleared}""").status)
            assertEquals(null, saved(), "after $cleared")
        }
    }
}
