// What a Compare send is answered when its command's block budget is spent: the sentence and the two amounts of
// POST /api/playground, from the real budget of a real head on an API key.
package splice.app.probe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.KnobWords
import splice.core.model.ModelRates
import splice.core.perf.PerfKeys
import splice.diagnostics.playground.PlaygroundHead
import splice.diagnostics.playground.PlaygroundHeadLookup
import splice.diagnostics.playground.PlaygroundRoute
import splice.diagnostics.playground.PlaygroundSource
import splice.diagnostics.probe.UpstreamPlaygroundProbe
import splice.usage.budgets.Budget
import splice.usage.budgets.BudgetAlert
import splice.usage.budgets.BudgetEnforcement
import splice.usage.budgets.BudgetSeedRuntime
import splice.usage.budgets.BudgetStore
import splice.usage.budgets.HeadPerfHistory
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.PerfRowsWindow
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val COMMAND = "capped"
private const val MODEL = "synthetic-model"
private const val REFUSALS = 50

/** A whole answer from the provider that never says what it used. */
private val ANSWER_WITHOUT_USAGE = listOf(
    """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m","role":"assistant",""" +
        """"status":"in_progress","content":[]}}""",
    """{"type":"response.output_text.delta","item_id":"m","output_index":0,"content_index":0,"delta":"hello"}""",
    """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"m","role":"assistant",""" +
        """"status":"completed","content":[{"type":"output_text","text":"hello"}]}}""",
    """{"type":"response.completed","response":{"id":"r","status":"completed","output":[]}}""",
).joinToString("") { "data: $it\n\n" }

/** One million fresh input tokens: one dollar on the test's rate card. */
private val ONE_DOLLAR = mapOf(
    PerfKeys.IN_TOKENS to 1_000_000L,
    PerfKeys.OUT_TOKENS to 0L,
    PerfKeys.CACHED_TOKENS to 0L,
    PerfKeys.CACHE_WRITE_TOKENS to 0L,
)

class BudgetRefusalAnswerTest {
    @TempDir
    lateinit var root: Path

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: BudgetStore
    private lateinit var enforcement: BudgetEnforcement

    @BeforeEach
    fun budgets() {
        Files.writeString(root.resolve("absent-auth.json"), """{"api_key":"synthetic-key"}""")
        store = BudgetStore(root.resolve("budgets.json"), {})
        enforcement = BudgetEnforcement(
            store,
            BudgetAlert { _, _ -> },
            HeadPerfHistory { PerfRowsSource { PerfRowsWindow(emptyList()) } },
            {},
            seed = BudgetSeedRuntime(scope),
        )
    }

    @AfterEach
    fun stop() {
        scope.cancel()
    }

    private fun cap(usd: Double) {
        store.replace(listOf(Budget(COMMAND, usd, KnobWords.BUDGET_BLOCK)))
    }

    /** Serves the Playground over a head whose model has a rate card and whose provider answers without usage. */
    private fun ApplicationTestBuilder.servePlayground() {
        val (managed, registry) = PlaygroundHeadFixture(root, enforcement, ModelRates(1.0, 0.1, 4.0))
            .build(scope, COMMAND, "api-key")
        val provider = HttpClient(
            MockEngine {
                val type = headersOf(HttpHeaders.ContentType, "text/event-stream")
                respond(ANSWER_WITHOUT_USAGE, HttpStatusCode.OK, type)
            },
        )
        val probe = UpstreamPlaygroundProbe(registry, provider)
        val head = PlaygroundHead(COMMAND, managed.auth)
        val route = PlaygroundRoute(PlaygroundHeadLookup { listOf(head) }, PlaygroundSource { probe })
        application { routing { post("/api/playground") { route.run(call.receiveText()).send(call) } } }
    }

    private suspend fun ApplicationTestBuilder.send(expected: HttpStatusCode): JsonObject {
        val reply = client.post("/api/playground") { setBody("""{"head":"$COMMAND","prompt":"hello"}""") }
        val body = reply.bodyAsText()
        assertEquals(expected, reply.status, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    @Test
    fun `a request whose provider reported no usage is not blamed on a missing rate card`() = testApplication {
        servePlayground()
        cap(5.0)
        send(HttpStatusCode.OK)
        cap(0.0)

        val sentence = send(HttpStatusCode.TooManyRequests).getValue("error").jsonPrimitive.content

        assertTrue("1 turn today could not be priced and is not counted." in sentence, sentence)
        assertFalse("rate card" in sentence, "the model has one: $sentence")
    }

    @Test
    fun `the refusal says one spend, in its sentence and in its amount, while other turns end`() = testApplication {
        servePlayground()
        cap(1.0)
        val ledger = enforcement.forHead(COMMAND, null)
        ledger.spent(System.currentTimeMillis(), MODEL, ONE_DOLLAR)
        val spending = AtomicBoolean(true)
        val otherTurns = thread {
            while (spending.get()) ledger.spent(System.currentTimeMillis(), MODEL, ONE_DOLLAR)
        }
        try {
            repeat(REFUSALS) {
                val refused = send(HttpStatusCode.TooManyRequests)
                val amount = String.format(Locale.ROOT, "$%.2f", refused.getValue("spent_usd").jsonPrimitive.double)
                val sentence = refused.getValue("error").jsonPrimitive.content

                assertTrue("an estimated $amount in API cost" in sentence, "spent_usd is $amount: $sentence")
            }
        } finally {
            spending.set(false)
            otherTurns.join()
        }
    }
}
