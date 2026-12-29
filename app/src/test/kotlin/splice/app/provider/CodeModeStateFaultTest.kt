// Faults around a script that must not cost the conversation anything: a file in the state folder that is not a
// conversation, and an engine that fails to close a script it has finished.
//
// Driven the way Claude Code drives a codex head in code mode, through /v1/messages.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private const val PROMPT = "Run the synthetic script."

class CodeModeStateFaultTest {

    @Test
    fun `one malformed conversation file is dropped alone and the parked script beside it goes on`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val talk = CodeModeConversation("synthetic-malformed-neighbour", PROMPT)
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val rig = CodeModeRig.start(this, tmp, ledger, webSocket = false)
            val asked = rig.turn(talk, gpt.exec("cell:c1 read"))
            talk.result(ledger.toolCall(talk, asked, rig), "synthetic contents")
        }
        val malformed = tmp.resolve("records-codex").resolve("a".repeat(64) + ".jsonl")
        val change = """{"key":"x","records":[],"removed":[],"expired":[]}"""
        Files.writeString(malformed, """{"records":[{}]}""" + "\n" + change + "\n")

        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val rig = CodeModeRig.start(this, tmp, ledger, webSocket = false)
            val answer = rig.turn(talk, gpt.answer("synthetic answer"))

            val context = "${answer.describe()}\n${ledger.summary(rig)}"
            assertNull(answer.error, context)
            val read = ledger.reads().last().input
            assertTrue(read.any { JsonScalars.str(it, "type") == "custom_tool_call_output" }, context)
            assertTrue("synthetic contents" in read.toString(), context)
            assertFalse(Files.exists(malformed), "the malformed file stayed")
        }
    }

    @Test
    fun `a script that finished keeps its output when its engine fails to close it`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val head = CodeModeRigHead(webSocket = false, runtime = { StuckRuntime() })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("synthetic-failed-close", PROMPT)

            val answer = rig.turn(talk, gpt.exec("cell:c1"), gpt.answer("synthetic answer"))

            val context = "${answer.describe()}\n${ledger.summary(rig)}"
            assertNull(answer.error, context)
            assertTrue("synthetic answer" in answer.text, context)
            assertTrue("finished c1" in ledger.reads().last().input.toString(), context)
        }
    }

    /** The scripted runtime, whose cells cannot be closed. */
    private class StuckRuntime : NativeCodeModeLifecycle {
        private val scripts = ScriptedCodeModeRuntime()

        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell =
            StuckCell(scripts.startNativeSession(sessionKey, source, tools, descriptions, options))

        override fun close() = Unit
    }

    private class StuckCell(private val cell: NativeCodeModeCell) : NativeCodeModeCell by cell {
        override suspend fun observe(yieldTimeMs: Long): CodeModeStep = cell.observe(yieldTimeMs)

        override fun close(): Unit = throw IOException("synthetic close failure")
    }
}
