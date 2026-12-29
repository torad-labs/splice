package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path

class CodeModeProgressEchoTest {
    @Test
    fun `progress echoed before a callback keeps the script running and reaches GPT once`(@TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val gpt = ScriptedGpt()
                val ledger = BackendLedger(this, gpt)
                val head = CodeModeRigHead(webSocket = false, runtime = { NotifyingRuntime() })
                val rig = CodeModeRig.start(this, tmp, ledger, head)
                val talk = CodeModeConversation("synthetic-progress", "Run the script.")
                val first = rig.turn(talk, gpt.exec("read after progress"))
                assertEquals("native-progress", first.text)
                talk.result(talk.answered(first).single(), "accepted")

                val reply = rig.turn(talk, gpt.waitOn("stable"), gpt.answer("done"))
                assertEquals("done", reply.text, reply.describe())
                val input = ledger.reads().last().input
                val progress = input.filter { "native-progress" in it.toString() }.single()
                assertEquals("custom_tool_call_output", JsonScalars.str(progress, "type"))
                assertEquals("native-progress", JsonScalars.str(progress, "output"))
                assertTrue(input.any { "Script running with cell ID stable" in it.toString() })
                assertTrue(input.any { "finished after the wait" in it.toString() })
            }
        }

    private class NotifyingRuntime : NativeCodeModeLifecycle {
        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell {
            checkNotNull(options.notifications).deliver(
                NativeCodeModeNotification(sessionKey, "stable", checkNotNull(options.toolCallId), "native-progress"),
            )
            val steps = listOf(
                CodeModeStep.Calls(listOf(CodeModeCall("read", "Read", JsonObject(emptyMap())))),
                CodeModeStep.Yielded("stable", "after the callback"),
                CodeModeStep.Completed("finished after the wait"),
            )
            return ScriptedCodeModeCell("stable", ArrayDeque(steps))
        }

        override fun close() = Unit
    }
}
