// A budget the operator takes back (docs/specs/server-mode.md, F5): one limit named null goes and the other stays, and
// a budget left with none is removed, for good.
package splice.server.budget

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.server.ServerRig
import splice.server.routes.ServerAnswer
import java.nio.file.Path

internal class BudgetRemovalTest {
    @TempDir lateinit var state: Path

    private val rig = ServerRig()

    @AfterEach
    fun stop() {
        rig.close()
    }

    private fun set(api: BudgetApi, body: String): ServerAnswer =
        runBlocking { api.set(Json.parseToJsonElement(body).jsonObject) }

    private fun done(answer: ServerAnswer): JsonObject = assertInstanceOf(ServerAnswer.Done::class.java, answer).body

    @Test
    fun `a limit named null goes, and a budget left with none is removed for good`() {
        val api = rig.open(state, emptyList()).books.budgetApi
        done(set(api, """{"scope":"team","name":"core","daily_usd":40,"monthly_usd":500}"""))

        val daily = done(set(api, """{"scope":"team","name":"core","monthly_usd":null}"""))
        assertEquals(JsonNull, daily.getValue("monthly_usd"))
        assertEquals("40.0", daily.getValue("daily_usd").jsonPrimitive.content)

        val gone = done(set(api, """{"scope":"team","name":"core","daily_usd":null}"""))
        assertEquals("true", gone.getValue("removed").jsonPrimitive.content)
        rig.close()
        val reopened = rig.open(state, emptyList()).books.budgetApi
        assertTrue(done(reopened.list()).getValue("budgets").jsonArray.isEmpty())

        val again = set(reopened, """{"scope":"team","name":"core","daily_usd":null,"monthly_usd":null}""")
        val why = assertInstanceOf(ServerAnswer.Refused::class.java, again).why
        assertTrue("team core has no budget" in why, why)
    }
}
