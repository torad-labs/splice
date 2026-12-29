package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.turn.TurnOutcome
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions

/** The fake host owns observable session state; record eviction must never reset that host state. */
class CodeModeNativeSessionLifetimeTest : CodeModeBridgeTestSupport() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `session values survive execution record eviction while client liveness is unknown`(cache: Boolean) = runTest {
        val host = StatefulHost()
        val policy = if (cache) CodeModeRetention(bytes = 1) else CodeModeRetention(perConversation = 1)
        val bridge = bridge(host, retention = policy)
        val first = ArrayDeque(listOf(outerOutcome(outer("store", STORE_SOURCE)), completedOutcome()))
        bridge.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(first.removeFirst())
        }.turn()
        val input = nextTurn(bridge, outerOutcome(outer("load", LOAD_SOURCE)), completedOutcome())
        val output = output(input, "load")
        assertTrue(output.toString().contains("kept"), "record eviction reset the native session store")
        bridge.onHeadStop()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a yielded cell survives another cell admitted under execution record pressure`(cache: Boolean) = runTest {
        val host = StatefulHost()
        val policy = if (cache) CodeModeRetention(bytes = 1) else CodeModeRetention(perConversation = 1)
        val bridge = bridge(host, retention = policy)
        val first = ArrayDeque(listOf(outerOutcome(outer("first", YIELD_SOURCE)), completedOutcome()))
        bridge.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
            RoundResult.Outcome(first.removeFirst())
        }.turn()
        val input = nextTurn(
            bridge,
            outerOutcome(outer("second", OTHER_SOURCE)),
            outerOutcome(CodeModeNativeFixtures.waitCall("wait-first", "first-cell")),
            completedOutcome(),
        )
        assertTrue(output(input, "wait-first").toString().contains("suffix"))
        assertTrue(host.held.closed, "the wait that finished the cell did not close its engine")

        nextTurn(bridge, outerOutcome(outer("parked", PARKED_SOURCE)), completedOutcome())
        assertFalse(host.parked.closed, "the cell must still be yielded when the head stops")
        bridge.onHeadStop()
        assertTrue(host.parked.closed, "head stop did not close the yielded native engine")
    }

    /** The conversation's next request, on another model, answered by [replies]: the input of its last post. */
    private suspend fun nextTurn(bridge: CodexCodeModeBridge, vararg replies: TurnOutcome.Success): JsonArray {
        val pending = ArrayDeque(replies.toList())
        var input = JsonArray(emptyList())
        val next = bridge.interceptor(
            turn(model = "gpt-6-sol"),
            disableParallel = false,
        ).intercept(nextRequest(), RecordingSink()) { body ->
            input = Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray
            RoundResult.Outcome(pending.removeFirst())
        }.turn()
        assertTrue(next is TurnOutcome.Success, next.toString())
        return input
    }

    private fun nextRequest(): String = """{"input":[{"role":"developer","content":"s"},""" +
        """{"role":"user","content":"next"}]}"""

    private fun output(input: JsonArray, id: String): JsonObject = input.filterIsInstance<JsonObject>().single {
        JsonScalars.str(
            it,
            "call_id",
        ) == id && JsonScalars.str(it, "type") in OUTPUT_TYPES
    }

    /** It never closes a cell itself, so a closed cell is one the bridge closed. */
    private class StatefulHost : NativeCodeModeLifecycle {
        private val values = mutableMapOf<String, String>()
        val held =
            Cell(
                "first-cell",
                ArrayDeque(listOf(CodeModeStep.Yielded("first-cell", "prefix"), CodeModeStep.Completed("suffix"))),
            )
        val parked = Cell("parked-cell", ArrayDeque(listOf(CodeModeStep.Yielded("parked-cell", "parked"))))

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell =
            error("Native lifecycle must be used")

        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell = when (source) {
            STORE_SOURCE -> {
                values[sessionKey] = "kept"
                Cell("stored-cell", ArrayDeque(listOf(CodeModeStep.Completed(""))))
            }
            LOAD_SOURCE -> Cell(
                "loaded-cell",
                ArrayDeque(listOf(CodeModeStep.Completed(values[sessionKey] ?: "missing"))),
            )
            YIELD_SOURCE -> held
            PARKED_SOURCE -> parked
            OTHER_SOURCE -> Cell("other-cell", ArrayDeque(listOf(CodeModeStep.Completed("other"))))
            else -> error("Unexpected source")
        }

        override fun closeSession(sessionKey: String) { values.remove(sessionKey) }
        override fun close() { values.clear() }
    }

    private class Cell(override val cellId: String, private val steps: ArrayDeque<CodeModeStep>) : NativeCodeModeCell {
        var closed = false
        override suspend fun submitResults(results: List<CodeModeResult>) { check(!closed) }
        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)
        override suspend fun observe(yieldTimeMs: Long): CodeModeStep { check(!closed); return steps.removeFirst() }
        override suspend fun terminate(): CodeModeStep {
            closed = true; return CodeModeStep.Completed(
                "",
                terminated = true,
            )
        }
        override fun close() { closed = true }
    }
}

private const val STORE_SOURCE = "store('x','kept')"
private const val LOAD_SOURCE = "text(load('x'))"
private const val YIELD_SOURCE = "text('prefix'); await yield_control(); text('suffix')"
private const val OTHER_SOURCE = "text('other')"
private const val PARKED_SOURCE = "text('parked'); await yield_control()"

private val OUTPUT_TYPES = setOf("custom_tool_call_output", "function_call_output")
