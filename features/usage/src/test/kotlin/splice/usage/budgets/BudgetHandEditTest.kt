// A budgets.json edited by hand is held to the rules a PUT is: a row splice can't enforce makes the file unreadable, with
// the reason in GET /api/budgets and in the daemon's log, and never a cap that looks saved and stops nothing.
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

private const val SAVED = """{"budgets":[{"head":"claude","daily_usd":5.0,"action":"block"}]}"""

class BudgetHandEditTest {
    @TempDir
    lateinit var tmp: Path

    private val file: Path get() = tmp.resolve("budgets.json")
    private val logged = mutableListOf<String>()

    private fun ApplicationTestBuilder.serveBudgets() {
        val store = BudgetStore(file, { logged += it })
        val routes = BudgetRoutes({ store }, ConfigService(StatePaths(baseOverride = tmp.resolve("state"))))
        application {
            routing {
                get("/api/budgets") { routes.read().send(call) }
                put("/api/budgets") { routes.write(call.receiveText()).send(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.answer(): JsonObject =
        Json.parseToJsonElement(client.get("/api/budgets").bodyAsText()).jsonObject

    /** Why the answer lists no budget, or null when it says none. */
    private fun why(answer: JsonObject): String? = answer.getValue("unreadable").jsonPrimitive.contentOrNull

    @Test
    fun `a row splice can't enforce is named, not listed as a cap`() = testApplication {
        val edits = mapOf(
            """{"head":"claude","daily_usd":1.0,"action":"blok"}""" to
                "The action must be warn or block, not 'blok'.",
            """{"head":"claude","daily_usd":-1.0,"action":"block"}""" to "The daily cap can't be negative.",
            """{"head":" ","daily_usd":1.0,"action":"block"}""" to "Every budget needs a head.",
            """{"head":"claude","daily_usd":9.0,"action":"warn"},""" +
                """{"head":"claude","daily_usd":1.0,"action":"block"}""" to
                "Each head can have only one budget (more than one for claude).",
        )
        serveBudgets()
        edits.entries.forEachIndexed { version, (rows, reason) ->
            Files.writeString(file, """{"budgets":[$rows]}""")
            Files.setLastModifiedTime(file, FileTime.fromMillis((version + 1) * 1_000L))
            val read = answer()

            assertEquals(0, read.getValue("budgets").jsonArray.size, "$rows must not read as a cap in force: $read")
            assertTrue(reason in why(read).orEmpty(), "$rows is answered with its reason: $read")
            assertTrue(logged.any { reason in it }, "and the daemon's log says it: $logged")
        }
    }

    @Test
    fun `a PUT replaces a hand edit splice can't enforce`() = testApplication {
        Files.writeString(file, """{"budgets":[{"head":"claude","daily_usd":1.0,"action":"blok"}]}""")
        serveBudgets()
        assertTrue("'blok'" in why(answer()).orEmpty(), "the edit is reported before the repair")

        assertEquals(HttpStatusCode.OK, client.put("/api/budgets") { setBody(SAVED) }.status)

        val repaired = answer()
        assertNull(why(repaired))
        val row = repaired.getValue("budgets").jsonArray.single().jsonObject
        assertEquals("block", row.getValue("action").jsonPrimitive.content)
        assertEquals("5.0", row.getValue("daily_usd").jsonPrimitive.content)
    }
}
