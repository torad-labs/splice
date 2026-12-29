// A budget changed while another change is under way (docs/specs/server-mode.md, F5): each change lands against what is
// set as it is written, a change is answered from what it set, and a limit no file can hold is refused.
package splice.server.budget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import splice.core.util.LogSink
import splice.server.ServerRig
import splice.server.routes.ServerAnswer
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

internal class BudgetChangeTest {
    @TempDir lateinit var state: Path

    /** What runs once, as the server logs that the budget of team core was set: before that change is answered. */
    private val asCoreIsSet = AtomicReference<Runnable?>(null)

    private val rig = ServerRig(
        log = LogSink { line -> if ("budget of team core set" in line) asCoreIsSet.getAndSet(null)?.run() },
    )

    @AfterEach
    fun stop() {
        rig.close()
    }

    private fun body(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun done(answer: ServerAnswer): JsonObject = assertInstanceOf(ServerAnswer.Done::class.java, answer).body

    @Test
    fun `two changes that each name another limit of one budget both land`() = runBlocking {
        val api = rig.open(state, emptyList()).books.budgetApi
        done(api.set(body("""{"scope":"team","name":"core","daily_usd":1,"monthly_usd":1000}""")))

        for (round in 2..ROUNDS) {
            coroutineScope {
                launch(Dispatchers.Default) {
                    done(api.set(body("""{"scope":"team","name":"core","daily_usd":$round}""")))
                }
                launch(Dispatchers.Default) {
                    done(api.set(body("""{"scope":"team","name":"core","monthly_usd":${round * 1000}}""")))
                }
            }
            val budget = done(api.list()).getValue("budgets").jsonArray.single().jsonObject
            assertEquals("$round.0", budget.getValue("daily_usd").jsonPrimitive.content, "round $round")
            assertEquals("${round * 1000}.0", budget.getValue("monthly_usd").jsonPrimitive.content, "round $round")
        }
    }

    @Test
    fun `a change is answered with what it set, though the budget is removed before the answer`() = runBlocking {
        val api = rig.open(state, emptyList()).books.budgetApi
        asCoreIsSet.set(
            Runnable {
                val gone = runBlocking { api.set(body("""{"scope":"team","name":"core","daily_usd":null}""")) }
                assertEquals("true", done(gone).getValue("removed").jsonPrimitive.content)
            },
        )

        val set = done(api.set(body("""{"scope":"team","name":"core","daily_usd":40}""")))

        assertEquals("40.0", set.getValue("daily_usd").jsonPrimitive.content)
        assertEquals("ok", set.getValue("state").jsonPrimitive.content)
        assertTrue(done(api.list()).getValue("budgets").jsonArray.isEmpty())
    }

    @Test
    fun `a limit too large to be a number is refused, and sets nothing`() = runBlocking {
        val api = rig.open(state, emptyList()).books.budgetApi

        val answer = api.set(body("""{"scope":"team","name":"core","daily_usd":1e400}"""))

        val why = assertInstanceOf(ServerAnswer.Refused::class.java, answer).why
        assertTrue("must each be a positive number" in why, why)
        assertTrue(done(api.list()).getValue("budgets").jsonArray.isEmpty())
    }
}

// Before changes were merged under the book's lock, the first round already lost one; this many leaves no doubt.
private const val ROUNDS = 25
