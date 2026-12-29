// PUT /api/budgets replaces every budget, so only a body that names `budgets` may do it: a misspelled field is answered
// 400 and the saved caps stay.
package splice.usage.budgets

import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Path

private const val TWO_CAPS = """{"budgets":[{"head":"claude","daily_usd":5.0,"action":"block"},""" +
    """{"head":"codex","daily_usd":2.0,"action":"warn"}]}"""

class BudgetPutBodyTest {
    @TempDir
    lateinit var tmp: Path

    private fun ApplicationTestBuilder.serveBudgets() {
        val store = BudgetStore(tmp.resolve("budgets.json"))
        val routes = BudgetRoutes({ store }, ConfigService(StatePaths(baseOverride = tmp.resolve("state"))))
        application {
            routing {
                get("/api/budgets") { routes.read().send(call) }
                put("/api/budgets") { routes.write(call.receiveText()).send(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.saved(): JsonArray =
        Json.parseToJsonElement(client.get("/api/budgets").bodyAsText()).jsonObject.getValue("budgets").jsonArray

    @Test
    fun `a body with budgets misspelled is refused and every saved cap stays`() = testApplication {
        serveBudgets()
        assertEquals(HttpStatusCode.OK, client.put("/api/budgets") { setBody(TWO_CAPS) }.status)

        for (body in listOf("""{"budget":[]}""", "{}")) {
            val refused = client.put("/api/budgets") { setBody(body) }

            assertEquals(HttpStatusCode.BadRequest, refused.status, body)
            assertTrue("budgets" in refused.bodyAsText(), "the answer names the field: ${refused.bodyAsText()}")
            val kept = saved().map { row -> row.jsonObject.getValue("head").jsonPrimitive.content }
            assertEquals(listOf("claude", "codex"), kept, body)
        }
    }

    @Test
    fun `an empty budgets list still clears them all`() = testApplication {
        serveBudgets()
        assertEquals(HttpStatusCode.OK, client.put("/api/budgets") { setBody(TWO_CAPS) }.status)

        val cleared = client.put("/api/budgets") { setBody("""{"budgets":[]}""") }

        assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
        assertEquals(0, saved().size)
    }
}
