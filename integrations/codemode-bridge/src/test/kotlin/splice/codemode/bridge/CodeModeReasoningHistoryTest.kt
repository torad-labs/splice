// NEW: a parked script is not cut off by the reasoning the client replays
// from EARLIER turns. The reader counted a replay item as new content when its slot was not among the
// record's native segments, and those hold only replay no function_call follows: every reasoning item
// before an earlier ordinary tool call failed that test. So in any conversation with reasoning, every
// resume read as the operator steering: live after the V4-336 install, 35 of 49 new records ended
// "additional client content arrived" with every result back, and the one caught body carried only a
// role=system message after its results, with 63 reasoning items in its history. The history before
// the baseline is already held by its digest and its native segments before the reader runs.
package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.CodeModeWireItems.appended
import splice.core.turn.TurnOutcome
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep

/** An earlier turn's tool round, its reasoning replayed before its call, as a lite builder sends it. */
private const val OPENING = """{"input":[{"role":"developer","content":"s"},""" +
    """{"role":"user","content":"Fix the build."},""" +
    """{"type":"reasoning","id":"rs_earlier","summary":[],"encrypted_content":"e"},""" +
    """{"type":"function_call","call_id":"call_earlier","name":"Read","arguments":"{}"},""" +
    """{"type":"function_call_output","call_id":"call_earlier","output":"earlier"}]}"""

private const val PREFACE = "I'll read the config and fix it."

class CodeModeReasoningHistoryTest : CodeModeBridgeTestSupport() {

    @Test
    fun `a system message after the results waits for the output in a history with reasoning`() =
        runTest {
            val runtime = runtime()
            val manager = bridge(runtime)
            val (read, edit) = start(manager)
            val late = Json.parseToJsonElement("""{"role":"system","content":"A peer's message."}""")

            val posted = resume(
                manager,
                appended(history(read, edit), late),
                CodeModeResult(read, "A"),
                CodeModeResult(edit, "B"),
            )

            assertEquals(2, runtime.cell.advances, "the script got its results before the message")
            assertTrue("both done" in scriptOutput(posted), scriptOutput(posted))
            assertEquals(listOf(late), afterOutput(posted), "the message follows the script's output")
        }

    @Test
    fun `reasoning the client adds after the results still stops the script`() = runTest {
        val runtime = runtime()
        val manager = bridge(runtime)
        val (read, edit) = start(manager)
        val added = Json.parseToJsonElement("""{"type":"reasoning","id":"rs_added","summary":[]}""")

        val posted = resume(
            manager,
            appended(history(read, edit), added),
            CodeModeResult(read, "A"),
            CodeModeResult(edit, "B"),
        )

        assertEquals(1, runtime.cell.advances, "replay nobody put in the tail is new content")
        assertInterrupted(posted)
        assertEquals(listOf(added), afterOutput(posted), "the new reasoning follows the script's output")
    }

    @Test
    fun `a script's own preface, replayed in a history with reasoning, is not new content`() = runTest {
        val runtime = runtime()
        val manager = bridge(runtime)
        val (read, edit) = start(manager, prefacedOutcome(PREFACE, outer()))
        val replayed = Json.parseToJsonElement("""{"role":"assistant","content":"$PREFACE"}""")

        resume(
            manager,
            history(read, edit, opening = appended(OPENING, replayed)),
            CodeModeResult(read, "A"),
            CodeModeResult(edit, "B"),
        )

        assertEquals(2, runtime.cell.advances, "the preface is the record's continuity: the script got its results")
    }

    @Test
    fun `reasoning nothing recorded before the script's preface is new content`() = runTest {
        val runtime = runtime()
        val manager = bridge(runtime)
        val (read, edit) = start(manager, prefacedOutcome(PREFACE, outer()))
        val added = Json.parseToJsonElement("""{"type":"reasoning","id":"rs_added","summary":[]}""")
        val replayed = Json.parseToJsonElement("""{"role":"assistant","content":"$PREFACE"}""")

        val posted = resume(
            manager,
            history(read, edit, opening = listOf(added, replayed).fold(OPENING, CodeModeWireItems::appended)),
            CodeModeResult(read, "A"),
            CodeModeResult(edit, "B"),
        )

        assertEquals(1, runtime.cell.advances, "the tail starts at the baseline's end, not after the preface")
        assertInterrupted(posted)
        assertEquals(1, posted.count { it == added }, "the new reasoning goes out once: $posted")
        val prefaces = posted.indices.filter { PREFACE in posted[it].toString() }
        assertEquals(listOf(posted.indexOf(added) + 1), prefaces, "the preface goes out once, after it: $posted")
    }

    /** A script that asks for a Read and an Edit at once, then finishes. */
    private fun runtime() = ScriptedRuntime(
        ArrayDeque(
            listOf(
                CodeModeStep.Calls(listOf(call("read", "Read"), call("edit", "Edit"))),
                CodeModeStep.Completed("both done"),
            ),
        ),
    )

    /** The outer call starts the script on [OPENING]; the two client call ids it exposed. */
    private suspend fun start(
        manager: CodexCodeModeBridge,
        firstTurn: TurnOutcome = outerOutcome(),
    ): Pair<String, String> {
        val sink = RecordingSink()
        manager.interceptor(turn(), disableParallel = false).intercept(OPENING, sink) { RoundResult.Outcome(firstTurn) }
        val (read, edit) = sink.tools.map { it.id }
        return read to edit
    }

    /** The client's next request [body], carrying [results], succeeds: the input it posted upstream. */
    private suspend fun resume(
        manager: CodexCodeModeBridge,
        body: String,
        vararg results: CodeModeResult,
    ): List<JsonElement> {
        val posts = mutableListOf<String>()
        val outcome = manager.interceptor(turn(results = results.toList()), disableParallel = false)
            .intercept(body, RecordingSink()) {
                posts += it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        return Json.parseToJsonElement(posts.single()).jsonObject.getValue("input").jsonArray
    }

    private fun isOutput(item: JsonElement): Boolean =
        JsonScalars.str(item as? JsonObject, "type") == "custom_tool_call_output"

    private fun scriptOutput(posted: List<JsonElement>): String =
        posted.single(::isOutput).jsonObject.getValue("output").jsonPrimitive.content

    private fun afterOutput(posted: List<JsonElement>): List<JsonElement> =
        posted.drop(posted.indexOfFirst(::isOutput) + 1)

    /** The script was stopped with both client results in hand, and the model is told so. */
    private fun assertInterrupted(posted: List<JsonElement>) {
        val evidence = terminatedEvidence(scriptOutput(posted))
        assertEquals("interrupted", evidence.getValue("status").jsonPrimitive.content)
        val results = evidence.getValue("results").jsonArray
        assertEquals(listOf("A", "B"), results.map { it.jsonObject.getValue("output").jsonPrimitive.content })
        assertEquals(JsonArray(emptyList()), evidence["unresolved"])
    }

    /** [opening], then both calls, each with its output where [outputs] has one. */
    private fun history(
        read: String,
        edit: String,
        outputs: Map<String, String> = mapOf(read to "A", edit to "B"),
        opening: String = OPENING,
    ): String {
        val calls = listOf(read to "Read", edit to "Edit").flatMap { (id, name) ->
            listOfNotNull(
                """{"type":"function_call","call_id":"$id","name":"$name","arguments":"{}"}""",
                outputs[id]?.let { """{"type":"function_call_output","call_id":"$id","output":"$it"}""" },
            )
        }
        return calls.fold(opening) { body, item -> appended(body, Json.parseToJsonElement(item)) }
    }
}
