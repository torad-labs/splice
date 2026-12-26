package splice.app.instrumentation

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.app.control.perf.PerfHttpWork
import splice.storage.io.PerfWorkBudget
import splice.usage.testing.WorkBudgetMark

class PerfReplyOwnershipTest {
    @Test
    fun `expired nested cursors return gone and preserve partial head metadata through encoding`() = testApplication {
        val replies = mapOf(
            "rows" to """{"status":"partial","heads":
                {"one":{"status":"expired"},"two":{"status":"complete"}},"rows":[]}""",
            "events" to """{"status":"partial","metadata":
                {"status":"expired","reason":"cursor_retained_bytes_missing"}}""",
            "partial" to """{"status":"partial","heads":{"one":{"status":"busy"},"two":{"status":"complete"}}}""",
        ).mapValues { Json.parseToJsonElement(it.value).jsonObject }
        val work = PerfHttpWork()
        val budget = WorkBudgetMark()
        application {
            routing {
                replies.forEach { (path, body) ->
                    get("/$path") {
                        work.execute(call) {
                            work.respond(call, null) {
                                requireNotNull(PerfWorkBudget.acquire(1024)).retain(body, 1024)
                                body
                            }
                        }
                    }
                }
            }
        }
        replies.forEach { (path, body) ->
            val response = client.get("/$path")
            assertEquals(if (path == "partial") HttpStatusCode.OK else HttpStatusCode.Gone, response.status)
            assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
            assertEquals(body, Json.parseToJsonElement(response.bodyAsText()))
        }
        budget.assertGivenBack()
    }
}
