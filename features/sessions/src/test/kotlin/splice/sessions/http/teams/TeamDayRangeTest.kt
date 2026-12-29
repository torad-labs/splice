// ?day= on a team's day-scoped reads, as the board asks for it: a date the calendar takes but no millisecond clock can
// hold names no day splice could have kept, so it is refused as any other word is.
package splice.sessions.http.teams

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.transcript.SentTexts
import splice.sessions.http.ActivitySource
import splice.sessions.http.TeamRig
import java.nio.file.Path

// why: the UTC day epoch milliseconds run out in: it starts inside them and ends past Long.MAX_VALUE
private const val LAST_STARTED_DAY = "+292278994-08-17"

class TeamDayRangeTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }

    @Test
    fun `a day outside the milliseconds a clock can hold is refused by name`() = testApplication {
        val team = rig.team().id
        val reads = TeamsRoutes(
            teams = TeamSource { rig.store },
            heads = emptyMap(),
            registry = rig.registry,
            activity = ActivitySource { rig.stores },
            texts = SentTextSource { _, _, ids -> SentTexts(null, emptyMap(), ids) },
        ).reads
        application {
            routing {
                get("/api/teams/{id}/chat") {
                    reads.chat(call.parameters["id"].orEmpty(), call.request.queryParameters["day"]).send(call)
                }
                get("/api/teams/{id}/activity") {
                    reads.activity(call.parameters["id"].orEmpty(), call.request.queryParameters["day"]).send(call)
                }
            }
        }

        for (panel in listOf("chat", "activity")) {
            for (day in listOf(LAST_STARTED_DAY, "+999999999-12-31", "-999999999-01-01")) {
                val reply = client.get("/api/teams/$team/$panel") { parameter("day", day) }
                assertEquals(HttpStatusCode.BadRequest, reply.status, "$panel $day: ${reply.bodyAsText()}")
                val error = rig.json(reply.bodyAsText()).getValue("error").jsonPrimitive.content
                assertEquals("day is a UTC date, YYYY-MM-DD: $day", error)
            }
            val kept = client.get("/api/teams/$team/$panel") { parameter("day", "2026-09-18") }
            assertEquals(HttpStatusCode.OK, kept.status, kept.bodyAsText())
        }
    }
}
