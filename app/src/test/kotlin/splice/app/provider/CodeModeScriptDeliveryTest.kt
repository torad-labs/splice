// The client runs a script's tool call and hands its result in once. When the engine cannot take it, the client has
// nothing left to send: its next requests only ask how the script goes on. The script must then end and say so, instead
// of answering every one of them with nothing.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.clientscripts.ClientScriptRequest
import splice.codemode.bridge.clientscripts.ClientScriptResult
import splice.core.util.JsonScalars
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.io.IOException
import java.nio.file.Path

class CodeModeScriptDeliveryTest {

    @Test
    fun `a script whose engine takes no result ends and the model reads why`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val head = CodeModeRigHead(webSocket = false, runtime = { DeafRuntime() })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val tools = JsonArray(listOf("Read", SCRIPT_TOOL).map(::declared))
            val talk = CodeModeConversation("synthetic-lost-result", "Run the synthetic script.", tools)
            val script = talk.asked(rig.turn(talk, gpt.exec("cell:c1 read"))).single()
            val run = JsonScalars.str(script.input, "run").orEmpty()

            val call = checkNotNull(rig.clientScripts.step(run, ClientScriptRequest())).calls.single()
            val results = listOf(ClientScriptResult(call.id, "synthetic file contents"))
            rig.clientScripts.step(run, ClientScriptRequest(results = results))
            val done = checkNotNull(rig.clientScripts.step(run, ClientScriptRequest())).done.orEmpty()

            assertTrue("The script engine stopped before the script finished" in done, "the script answered: '$done'")
            talk.result(script.id, done)
            rig.turn(talk, gpt.answer("synthetic answer"))
            val read = ledger.reads().last().input.last { JsonScalars.str(it, "call_id") == "call_exec_1" }
            assertTrue("The script engine stopped before the script finished" in read.toString(), read.toString())
        }
    }

    private fun declared(name: String): JsonObject = buildJsonObject {
        put("name", name)
        put("description", "What $name does")
        putJsonObject("input_schema") { put("type", "object") }
    }

    private class DeafRuntime : NativeCodeModeLifecycle {
        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell = DeafCell()

        override fun close() = Unit
    }

    /** Asks for one tool call, takes no result, and goes on waiting for it. */
    private class DeafCell : NativeCodeModeCell {
        override val cellId = "c1"
        private var asked = false

        override suspend fun submitResults(results: List<CodeModeResult>): Unit = throw IOException("lost send")

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)

        override suspend fun observe(yieldTimeMs: Long): CodeModeStep {
            if (asked) return CodeModeStep.WaitingForResults(null)
            asked = true
            return CodeModeStep.Calls(listOf(CodeModeCall("c1-read", "Read", JsonObject(emptyMap()))))
        }

        override suspend fun terminate(): CodeModeStep = CodeModeStep.Completed("", terminated = true)

        override fun close() = Unit
    }
}
