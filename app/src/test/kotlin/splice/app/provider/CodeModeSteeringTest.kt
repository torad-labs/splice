package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.util.JsonScalars
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path

private const val STEER = "The user sent a new message while you were working:\nUse the second answer."

class CodeModeSteeringTest {
    @Test
    fun `a new prompt yields the foreground but the next wait still sees the result`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val head = CodeModeRigHead(webSocket = false, runtime = { ReadingRuntime() })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("steer", "Read the file.")
            val read = talk.answered(rig.turn(talk, gpt.exec("read"))).single()
            talk.result(read, "the file", STEER)
            val answer = rig.turn(talk, gpt.waitOn("reading"), gpt.answer("done"))
            val posts = ledger.reads()
            val first = posts[1].input
            assertTrue("Script running with cell ID reading" in first.toString(), first.toString())
            assertEquals(STEER, JsonScalars.str(first.last(), "content"))
            assertEquals("done", answer.text, answer.describe())
            val suffix = posts.last().input.single { JsonScalars.str(it, "type") == "function_call_output" }
            assertTrue("read: the file" in suffix.toString(), suffix.toString())
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "[Image: original 2400x1350, displayed at 1200x675. " +
                "Multiply coordinates by 2.00 to map to original image.]\n",
            "[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\nThe app was quit while you were working.",
        ],
    )
    fun `client notes accompany the completed result without preempting it`(note: String, @TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val gpt = ScriptedGpt()
                val ledger = BackendLedger(this, gpt)
                val head = CodeModeRigHead(webSocket = false, runtime = { ReadingRuntime() })
                val rig = CodeModeRig.start(this, tmp, ledger, head)
                val talk = CodeModeConversation("client-note", "Read the file.")
                val read = talk.answered(rig.turn(talk, gpt.exec("read"))).single()
                talk.result(read, "the file", note)

                val answer = rig.turn(talk, gpt.answer("done"))
                assertEquals("done", answer.text, answer.describe())
                val input = ledger.reads().last().input
                val output = input.single { JsonScalars.str(it, "type") == "custom_tool_call_output" }
                assertTrue("read: the file" in output.toString(), output.toString())
                assertEquals(note.trim(), JsonScalars.str(input.last(), "content")?.trim())
            }
        }

    /** The host can yield its current observation without cancelling the script or its accepted answer. */
    private class ReadingRuntime : NativeCodeModeLifecycle {
        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell = ReadingCell()

        override fun close() = Unit
    }

    private class ReadingCell : NativeCodeModeCell {
        override val cellId = "reading"
        private var answer: String? = null
        private var yielding = false

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
            submitResults(results)
            return observe(0)
        }

        override suspend fun submitResults(results: List<CodeModeResult>) {
            if (results.isNotEmpty()) answer = results.single().output
        }

        override suspend fun yieldObservation() {
            yielding = true
        }

        override suspend fun observe(yieldTimeMs: Long): CodeModeStep {
            if (yielding) {
                yielding = false
                return CodeModeStep.Yielded(cellId, "partial")
            }
            return answer?.let { CodeModeStep.Completed("read: $it") }
                ?: CodeModeStep.Calls(listOf(CodeModeCall("read", "Read", JsonObject(emptyMap()))))
        }

        override suspend fun terminate(): CodeModeStep = CodeModeStep.Completed("", terminated = true)
        override fun close() = Unit
    }
}
