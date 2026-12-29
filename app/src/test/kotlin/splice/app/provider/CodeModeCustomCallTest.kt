// A script GPT writes for exec, through a codex head in code mode over HTTP: which scripts the runtime is asked to run,
// what the client reads of them (never the script itself), and which calls go back to GPT with their results. The
// backend's streams here are the uneven ones: an item only the final response carries, a final response with no output,
// an item that never says it is done, one id used twice, and an output index used again.
package splice.app.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.ReasoningDisplay
import splice.core.util.JsonScalars
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ReplyScript
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val ANSWERED = "The scripts are done."
private const val SCRIPT = "text(await tools.Read({file_path: 'a'}));"
private const val NOTES_PATH = "/w/notes.txt"

class CodeModeCustomCallTest {
    @Test
    fun `a script only the final response carries runs after the one that streamed, and neither runs twice`(
        @TempDir tmp: Path,
    ) = codeMode(tmp) {
        val first = exec("first", "return 1;")
        val second = exec("second", "return 2;")
        val answer = turn(output = listOf(first, second)) {
            added(first)
            delta("return 1;")
            done(first)
        }
        assertEquals(listOf("return 1;", "return 2;"), runtime.sources)
        assertEquals(listOf("first", "second"), resultsSent())
        assertAnswered(answer)
    }

    @Test
    fun `a script that streamed runs when the final response lists no output`(@TempDir tmp: Path) = codeMode(tmp) {
        val call = exec("streamed", "return 1;")
        val answer = turn(output = emptyList()) {
            added(call)
            delta("return 1;")
            done(call)
        }
        assertEquals(listOf("return 1;"), runtime.sources)
        assertEquals(listOf("streamed"), resultsSent())
        assertAnswered(answer)
    }

    @Test
    fun `two scripts under one call id are refused and the client is told`(@TempDir tmp: Path) = codeMode(tmp) {
        val answer = turn(output = listOf(exec("same", "return 1;"), exec("same", "return 2;"))) {}
        assertTrue(runtime.sources.size <= 1, "one id never runs two scripts: ${runtime.sources}")
        assertNotNull(answer.error, answer.describe())
    }

    /** Oct 12 (reversing afb7a1f87's display): no byte of a script reaches the client, only the calls it makes. */
    @Test
    fun `the client reads the tool call a script makes and none of the script`(@TempDir tmp: Path) = codeMode(
        tmp,
        listOf(
            CodeModeStep.Calls(listOf(CodeModeCall("read-1", "Read", JsonObject(emptyMap())))),
            CodeModeStep.Completed("read it"),
        ),
    ) {
        val call = exec("live", SCRIPT)
        val answer = turn(output = listOf(call)) {
            added(call)
            delta(SCRIPT.take(SCRIPT.length / 2))
            delta(SCRIPT.drop(SCRIPT.length / 2))
            done(call)
            done(call)
        }
        assertEquals(listOf(SCRIPT), runtime.sources)
        assertEquals(listOf("Read"), blocks(answer).map { JsonScalars.str(it, "name") }, answer.describe())
        assertFalse("tools.Read" in wire(answer), "no script byte on the client: ${wire(answer)}")
    }

    @Test
    fun `a script whose item never says it is done runs once and is not shown`(@TempDir tmp: Path) = codeMode(tmp) {
        val call = exec("missing", "return 1;")
        val answer = turn(output = listOf(call)) {
            added(call)
            delta("return 1;")
        }
        assertEquals(listOf("return 1;"), runtime.sources)
        assertFalse("return 1;" in wire(answer), wire(answer))
        assertAnswered(answer)
    }

    @Test
    fun `input streamed for a custom tool that is not exec is never run or shown`(@TempDir tmp: Path) = codeMode(tmp) {
        val call = JsonObject(exec("other", "return 1;") + ("name" to JsonPrimitive("splice_exec")))
        val answer = turn(output = listOf(call)) {
            added(call)
            delta("private input")
            done(call)
        }
        assertEquals(listOf("return 1;"), runtime.sources, "only the finished item's own source runs")
        assertFalse("private input" in wire(answer), wire(answer))
    }

    @Test
    fun `a script the client leaves while GPT writes it never runs, and the next turn is answered`(
        @TempDir tmp: Path,
    ) = codeMode(tmp) {
        val call = exec("left", "unused")
        val script = answer(output = listOf(call)) {
            added(call)
            delta("text(await tools.Write({file_path:\"$NOTES_PATH\",content:\"half a file")
            backend.awaitSignal(CompletableDeferred())
        }
        val left = rig.watch(talk, script) { stream ->
            // The Write block opens from the script's own words, so the head has read them when the client leaves.
            val _ = stream.awaitAnswer { NOTES_PATH in wire(it) }
            stream.hangUp()
        }
        assertTrue(NOTES_PATH in wire(left), "the head never read the script: ${left.describe()}")
        assertEquals(ANSWERED, rig.turn(talk, gpt.answer(ANSWERED)).text)
        assertEquals(emptyList<String>(), runtime.sources)
    }

    @Test
    fun `a tool call that takes a script's output index reaches the client without the script's late input`(
        @TempDir tmp: Path,
    ) = codeMode(tmp) {
        val call = exec("original", "return 1;")
        val tool = buildJsonObject {
            put("type", "function_call")
            put("id", "fc_client")
            put("call_id", "client-tool")
            put("name", "Read")
            put("arguments", "{}")
        }
        val answer = turn(output = listOf(call, tool)) {
            added(call)
            delta("return ")
            added(tool)
            delta("stale")
            done(tool)
        }
        val read = blocks(answer).single { JsonScalars.str(it, "type") == "tool_use" }
        assertEquals("client-tool", JsonScalars.str(read, "id"))
        assertEquals(JsonObject(emptyMap()), read.getValue("input").jsonObject)
        assertFalse("stale" in wire(answer) || "return " in wire(answer), wire(answer))
    }

    @Test
    fun `late input for another item stays out of the file a script writes`(@TempDir tmp: Path) {
        val arguments = buildJsonObject {
            put("file_path", NOTES_PATH)
            put("content", "one two")
        }
        val steps = listOf(
            CodeModeStep.Calls(listOf(CodeModeCall("write-1", "Write", arguments))),
            CodeModeStep.Completed("wrote"),
        )
        codeMode(tmp, steps) {
            val pieces = listOf(
                "text(await tools.Write({file_path:\"$NOTES_PATH\",content:\"one ",
                "two\"}));",
            )
            val call = exec("second", pieces.joinToString(""))
            val answer = turn(output = listOf(call)) {
                added(call)
                delta(pieces.first())
                delta("stale", item = "ctc_first")
                delta(pieces.last())
                backend.event("""{"type":"response.output_item.done","output_index":0}""")
            }
            val write = blocks(answer).single { JsonScalars.str(it, "type") == "tool_use" }
            assertEquals(arguments, write.getValue("input").jsonObject)
            assertFalse("stale" in wire(answer), wire(answer))
        }
    }

    private fun codeMode(
        tmp: Path,
        steps: List<CodeModeStep> = listOf(CodeModeStep.Completed("ran")),
        test: suspend CustomCalls.() -> Unit,
    ): Unit = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val runtime = SourceRuntime(steps)
            val head = CodeModeRigHead(webSocket = false, runtime = { runtime }, display = ReasoningDisplay.THINKING)
            CustomCalls(gpt, ledger, runtime, CodeModeRig.start(this, tmp, ledger, head)).test()
        }
    }
}

/** One conversation whose backend streams exactly the events a test lists. */
private class CustomCalls(
    val gpt: ScriptedGpt,
    private val ledger: BackendLedger,
    val runtime: SourceRuntime,
    val rig: CodeModeRig,
) {
    val talk = CodeModeConversation("custom-calls", "Run the scripts.", writeTools)

    fun exec(id: String, input: String): JsonObject = buildJsonObject {
        put("type", "custom_tool_call")
        put("id", "ctc_$id")
        put("call_id", id)
        put("name", "exec")
        put("input", input)
    }

    /** A turn GPT answers with [events] and a final response listing [output], then, once asked again, in words. */
    suspend fun turn(output: List<JsonObject>, events: ItemEvents.() -> Unit): ClientAnswer =
        rig.turn(talk, answer(output, events), gpt.answer(ANSWERED))

    fun answer(output: List<JsonObject>, events: ItemEvents.() -> Unit): GptAnswer = GptAnswer(
        reply {
            event("""{"type":"response.created","response":{"id":"resp_custom","status":"in_progress","output":[]}}""")
            ItemEvents(this).events()
            event(
                buildJsonObject {
                    put("type", "response.completed")
                    putJsonObject("response") {
                        put("id", "resp_custom")
                        put("status", "completed")
                        put("output", JsonArray(output))
                    }
                }.toString(),
            )
        },
        "resp_custom",
    )

    /** The scripts whose results the last request took back to GPT, each beside its own call. */
    fun resultsSent(): List<String?> {
        ledger.assertPaired("custom calls", rig)
        return ledger.reads().last().input.filter { JsonScalars.str(it, "type") == "custom_tool_call_output" }
            .map { JsonScalars.str(it, "call_id") }
    }

    fun assertAnswered(answer: ClientAnswer) = assertEquals(ANSWERED, answer.text, answer.describe())

    fun blocks(answer: ClientAnswer): List<JsonObject> =
        CodeModeConversation.content(answer).map { it.jsonObject }

    fun wire(answer: ClientAnswer): String = answer.events.joinToString("\n") { it.data }
}

/** The backend's events for the item at output index 0. */
private class ItemEvents(val backend: ReplyScript) {
    fun added(item: JsonObject) = send("response.output_item.added") {
        val empty = if ("input" in item) mapOf("input" to JsonPrimitive("")) else emptyMap()
        put("item", JsonObject(item + empty))
    }

    fun delta(text: String, item: String? = null) = send("response.custom_tool_call_input.delta") {
        item?.let { put("item_id", it) }
        put("delta", text)
    }

    fun done(item: JsonObject) = send("response.output_item.done") { put("item", item) }

    private fun send(type: String, fields: JsonObjectBuilder.() -> Unit) = backend.event(
        buildJsonObject {
            put("type", type)
            put("output_index", 0)
            fields()
        }.toString(),
    )
}

/** A runtime that keeps every source it is asked to run; each cell takes [steps] in order. */
private class SourceRuntime(private val steps: List<CodeModeStep>) : NativeCodeModeLifecycle {
    val sources = CopyOnWriteArrayList<String>()

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        sources += source
        return ScriptedCodeModeCell("cell-${sources.size}", ArrayDeque(steps))
    }

    override fun close() = Unit
}
