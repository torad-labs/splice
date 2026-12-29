// A budgets.json edited by hand is held to the rules a PUT is, row by row. A row splice can't enforce is reported with
// what holds for its command now, in GET /api/budgets and in the daemon's log, and the other rows stay in force. A file
// that does not parse has no row to keep: no budget applies, and the reason is reported.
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

    /** Why the file could not be read, or null when it was. */
    private fun unreadable(answer: JsonObject): String? = answer.getValue("unreadable").jsonPrimitive.contentOrNull

    private fun capped(answer: JsonObject): List<String> = answer.getValue("budgets").jsonArray.map { row ->
        val (head, usd, action) = listOf("head", "daily_usd", "action").map { row.jsonObject.getValue(it) }
        "${head.jsonPrimitive.content} ${usd.jsonPrimitive.content} ${action.jsonPrimitive.content}"
    }

    /** Each row not in force: the command it names, and the reason. */
    private fun wrongRows(answer: JsonObject): List<Pair<String?, String>> =
        answer["wrong_rows"]?.jsonArray.orEmpty().map { it.jsonObject }.map { row ->
            row.getValue("command").jsonPrimitive.contentOrNull to row.getValue("reason").jsonPrimitive.content
        }

    /** Reads the file as edited to hold [rows], each version with a time of its own. */
    private suspend fun ApplicationTestBuilder.edited(version: Int, rows: String): JsonObject {
        Files.writeString(file, """{"budgets":[$rows]}""")
        Files.setLastModifiedTime(file, FileTime.fromMillis(version * 1_000L))
        return answer()
    }

    @Test
    fun `a wrong row is reported with what holds now, and the other rows stay in force`() = testApplication {
        val noCap = "This command has no cap until the row is fixed."
        val shape = "A row needs a head, an action (warn or block) and a daily_usd that is a number or null."
        val edits = mapOf(
            """{"head":"codex","daily_usd":1.0,"action":"blok"}""" to
                ("codex" to "codex: The action must be warn or block, not 'blok'. $noCap"),
            """{"head":"codex","daily_usd":-1.0,"action":"block"}""" to
                ("codex" to "codex: The daily cap can't be negative. $noCap"),
            """{"head":"codex","daily_usd":"five","action":"block"}""" to ("codex" to "codex: $shape $noCap"),
            """{"head":"codex","daily_usd":1.0}""" to ("codex" to "codex: $shape $noCap"),
            """{"head":" ","daily_usd":1.0,"action":"block"}""" to
                (null to "Row 2: Every budget needs a head. It caps nothing until the row is fixed."),
        )
        serveBudgets()
        edits.entries.forEachIndexed { index, (row, wrong) ->
            val read = edited(index + 1, """{"head":"claude","daily_usd":5.0,"action":"block"},$row""")

            assertEquals(listOf("claude 5.0 block"), capped(read), "the correct row stays, and $row is no cap: $read")
            assertEquals(listOf(wrong), wrongRows(read), "$row is answered with its reason: $read")
            assertNull(unreadable(read), "the file itself was read: $read")
            assertTrue(logged.any { wrong.second in it }, "and the daemon's log says it: $logged")
        }
    }

    @Test
    fun `of two rows for one command the first correct one counts, and the other is reported`() = testApplication {
        val warn = """{"head":"codex","daily_usd":9.0,"action":"warn"}"""
        val block = """{"head":"codex","daily_usd":1.0,"action":"block"}"""
        val blok = """{"head":"codex","daily_usd":2.0,"action":"blok"}"""
        serveBudgets()

        val twice = edited(1, "$warn,$block")
        assertEquals(listOf("codex 9.0 warn"), capped(twice))
        assertEquals(
            listOf(
                "codex" to "codex: Row 2 is another budget for this command. Row 1 counts for it: warn at $9.00 a day.",
            ),
            wrongRows(twice),
        )

        val wrongFirst = edited(2, "$blok,$block")
        assertEquals(listOf("codex 1.0 block"), capped(wrongFirst), "a wrong row takes no correct one's place")
        assertEquals(
            listOf(
                "codex" to "codex: The action must be warn or block, not 'blok'. " +
                    "Row 2 counts for it: block at $1.00 a day.",
            ),
            wrongRows(wrongFirst),
        )
    }

    @Test
    fun `a file that does not parse leaves no budget in force and says why`() = testApplication {
        serveBudgets()
        Files.writeString(file, """{"budgets":[{"head":"claude","daily_usd":5.0,"action":"block"}""")

        val read = answer()

        assertEquals(emptyList<String>(), capped(read))
        assertEquals(emptyList<Pair<String?, String>>(), wrongRows(read))
        val why = unreadable(read).orEmpty()
        assertTrue("could not be read" in why && "every head runs with no budget" in why, why)
    }

    @Test
    fun `a PUT replaces a hand edit splice can't enforce`() = testApplication {
        Files.writeString(file, """{"budgets":[{"head":"claude","daily_usd":1.0,"action":"blok"}]}""")
        serveBudgets()
        assertEquals(listOf("claude"), wrongRows(answer()).map { it.first }, "the edit is reported before the repair")

        assertEquals(HttpStatusCode.OK, client.put("/api/budgets") { setBody(SAVED) }.status)

        val repaired = answer()
        assertNull(unreadable(repaired))
        assertEquals(emptyList<Pair<String?, String>>(), wrongRows(repaired))
        val row = repaired.getValue("budgets").jsonArray.single().jsonObject
        assertEquals("block", row.getValue("action").jsonPrimitive.content)
        assertEquals("5.0", row.getValue("daily_usd").jsonPrimitive.content)
    }
}
