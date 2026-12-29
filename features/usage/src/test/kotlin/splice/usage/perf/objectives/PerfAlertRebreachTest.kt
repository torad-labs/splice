package splice.usage.perf.objectives

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.PerfWorkBudget
import java.nio.file.Path

class PerfAlertRebreachTest {
    /** The rule's latest event as GET /api/perf/alerts/status serves it, after the scheduler's evaluation at [at]. */
    private fun statusAfter(fixture: ObjectiveFixture, at: Long): JsonObject {
        fixture.evaluate(at)
        var body = ""
        testApplication {
            application {
                routing {
                    get("/api/perf/alerts/status") {
                        val status = fixture.engine.status()
                        try {
                            call.respondText(status.toString())
                        } finally {
                            PerfWorkBudget.release(status)
                        }
                    }
                }
            }
            body = client.get("/api/perf/alerts/status").bodyAsText()
        }
        return Json.parseToJsonElement(body).jsonObject.event()
    }

    @Test
    fun `a breach right after recovery holds again and notifies as a new incident`(@TempDir tmp: Path) {
        ObjectiveFixture(tmp).use { fixture ->
            fixture.configure(objectiveSettings(delivery = true).replace("\"cooldown_ms\":30000", "\"cooldown_ms\":0"))
            fixture.delivery.completion = "delivered"
            statusAfter(fixture, 120_000)
            statusAfter(fixture, 125_000)
            val first = statusAfter(fixture, 130_000)
            assertEquals("firing", first.text("state"))
            assertEquals(1, fixture.delivery.events.size)

            fixture.duration = 40.0
            statusAfter(fixture, 135_000)
            assertEquals("resolved", statusAfter(fixture, 145_000).text("state"))

            fixture.duration = 200.0
            val again = statusAfter(fixture, 150_000)
            assertEquals("pending", again.text("state"), "the new breach has not been held for hold_ms yet")
            assertEquals(150_000L, again.long("pending_since_ms"))
            assertEquals(0L, again.long("hold_observed_ms"))
            assertEquals("pending", statusAfter(fixture, 155_000).text("state"))

            val second = statusAfter(fixture, 160_000)
            assertEquals("firing", second.text("state"))
            assertNotEquals(first.text("alert_id"), second.text("alert_id"))
            assertEquals(2, fixture.delivery.events.size, "the second incident reaches the webhook")
            assertEquals(second.text("alert_id"), fixture.delivery.events.last().text("alert_id"))
        }
    }
}
