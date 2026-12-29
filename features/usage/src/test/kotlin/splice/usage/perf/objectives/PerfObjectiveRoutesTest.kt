package splice.usage.perf.objectives

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.PerfWorkBudget
import java.nio.file.Files
import java.nio.file.Path

/** The objective and alert routes as the control mount serves them: the store's and the engine's own replies. */
class PerfObjectiveRoutesTest {
    private fun served(fixture: ObjectiveFixture, request: suspend (HttpClient) -> HttpResponse): JsonObject {
        var body = ""
        testApplication {
            application {
                routing {
                    get("/api/perf/objectives") { reply(call, fixture.store.settings()) }
                    put("/api/perf/objectives") {
                        reply(call, fixture.store.update(Json.parseToJsonElement(call.receiveText()).jsonObject))
                    }
                    get("/api/perf/alerts/status") { reply(call, fixture.engine.status()) }
                    get("/api/perf/alerts") {
                        val from = checkNotNull(call.request.queryParameters["from"]).toLong()
                        val until = checkNotNull(call.request.queryParameters["until"]).toLong()
                        reply(call, fixture.engine.history(from, until))
                    }
                }
            }
            body = request(client).bodyAsText()
        }
        return Json.parseToJsonElement(body).jsonObject
    }

    private suspend fun reply(call: ApplicationCall, result: JsonObject) {
        try {
            call.respondText(result.toString())
        } finally {
            PerfWorkBudget.release(result)
        }
    }

    @Test
    fun `history from a closed engine says it is partial instead of an empty ok`(@TempDir tmp: Path) {
        ObjectiveFixture(tmp).use { fixture ->
            fixture.configure()
            fixture.evaluate(120_000)
            val live = served(fixture) { it.get("/api/perf/alerts?from=0&until=200000") }
            assertEquals("ok", live.text("status"))
            assertEquals(1, (live.getValue("events") as JsonArray).size)

            fixture.engine.close()
            val closed = served(fixture) { it.get("/api/perf/alerts?from=0&until=200000") }
            assertEquals("partial", closed.text("status"), "the transition recorded above is no longer readable")
        }
    }

    @Test
    fun `a saved replacement answers ok while the shared work budget is full`(@TempDir tmp: Path) {
        ObjectiveFixture(tmp).use { fixture ->
            val full = checkNotNull(PerfWorkBudget.acquire(PerfWorkBudget.LIMIT_BYTES - PerfWorkBudget.retainedBytes()))
            val saved = full.use { served(fixture) { it.put("/api/perf/objectives") { setBody(objectiveSettings()) } } }
            assertEquals("ok", saved.text("status"))
            val stored = served(fixture) { it.get("/api/perf/objectives") }
            assertEquals(stored.text("revision"), saved.text("revision"))
            assertEquals(1, (stored.getValue("rules") as JsonArray).size)
        }
    }

    /** Publishes one evaluation over a journal of a small event and one padded to [padding] characters. */
    private fun statusAfterPublishing(directory: Path, padding: Int): JsonObject {
        Files.createDirectories(directory)
        return ObjectiveFixture(directory).use { fixture ->
            fixture.configure()
            Files.writeString(
                directory.resolve(JOURNAL),
                """{"events":[$SMALL_EVENT,{"as_of_ms":2,"pad":"${"x".repeat(padding)}"}],"expiredEvents":9}""",
            )
            fixture.restart()
            fixture.evaluate(120_000)
            served(fixture) { it.get("/api/perf/alerts/status") }
        }
    }

    @Test
    fun `a journal that fills exactly as its expired count gains a digit evicts one more event`(@TempDir tmp: Path) {
        assertEquals("ok", statusAfterPublishing(tmp.resolve("measured"), 1).text("status"))
        val measured = Files.size(tmp.resolve("measured").resolve(JOURNAL)).toInt()
        // Without the small event the document is exactly at the limit while it still counts nine expired events.
        val padding = 1 + JOURNAL_LIMIT - (measured - SMALL_EVENT.length - 1)

        val status = statusAfterPublishing(tmp.resolve("full"), padding)

        assertNull(status.text("reason"))
        assertEquals("ok", status.text("status"))
        assertTrue(checkNotNull(status.long("expired_events")) > 9)
        assertTrue(Files.size(tmp.resolve("full").resolve(JOURNAL)) <= JOURNAL_LIMIT)
    }
}

private const val JOURNAL = "objectives.json.alerts"
private const val SMALL_EVENT = """{"as_of_ms":1}"""
private const val JOURNAL_LIMIT = 131_072
