// The Write a script opens with streams to the client while GPT writes it (CodeModeStreamedWriteTest). What it streams
// must not depend on how the backend cut the script into deltas, and a code point escape JavaScript accepts must not
// stop it.
//
// Driven as Claude Code drives a codex head in code mode, through /v1/messages, in front of a scripted backend that
// streams the script a piece at a time.
package splice.app.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path

/** One character more than the reader looks for a Write's opening in. */
private const val PAST_THE_WINDOW = 4097
private const val FIXED = "The script had a syntax error; writing it again."

/** How long, in real time, the client waits for the text after the escape while GPT is paused. */
private const val EARLY_WAIT_MS = 10_000L

private val WRITE_TOOL = buildJsonArray {
    addJsonObject {
        put("name", "Write")
        put("description", "Write a file")
        putJsonObject("input_schema") { put("type", "object") }
    }
}

class CodeModeEarlyOpeningTest {
    @ParameterizedTest(name = "the padding is a delta of its own: {0}")
    @ValueSource(booleans = [false, true])
    fun `a Write that starts past the opening window is not streamed however the script was cut`(
        split: Boolean,
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            // The script never makes its Write, so a block the client sees is one the reader opened early.
            val broken = CodeModeStep.Completed("", error = "SyntaxError: Unexpected token ')'")
            val head = CodeModeRigHead(webSocket = false, runtime = { StepsRuntime(listOf(broken)) })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("late-opening-$split", "Write the script.", WRITE_TOOL)
            val padding = " ".repeat(PAST_THE_WINDOW)
            val opening = "await tools.Write({file_path:\"/w/late.js\",content:\"let a = 1;\"}))"
            val pieces = if (split) listOf(padding, opening) else listOf(padding + opening)
            val script = gpt.execInPieces(pieces, pieces.size, CompletableDeferred(Unit))

            val answer = rig.turn(talk, script, gpt.answer(FIXED))

            assertEquals(emptyList<AskedTool>(), talk.asked(answer), answer.describe())
            assertTrue(FIXED in answer.text, answer.describe())
        }
    }

    @Test
    fun `a zero-padded code point escape streams with the rest of the file`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val arguments = buildJsonObject {
                put("file_path", "/w/notes.txt")
                put("content", "After the escape, and the end")
            }
            val steps = listOf(
                CodeModeStep.Calls(listOf(CodeModeCall("write-1", "Write", arguments))),
                CodeModeStep.Completed("wrote"),
            )
            val head = CodeModeRigHead(webSocket = false, runtime = { StepsRuntime(steps) })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("padded-escape", "Write the notes.", WRITE_TOOL)
            val gate = CompletableDeferred<Unit>()
            val pieces = listOf(
                "await tools.Write({file_path:\"/w/notes.txt\",",
                "content:\"\\u{0000",
                "0041}fter the escape",
                ", and the end\"});",
            )
            var early: String? = null

            val answer = rig.watch(talk, gpt.execInPieces(pieces, pieces.lastIndex, gate)) { stream ->
                early = withTimeoutOrNull(EARLY_WAIT_MS) {
                    stream.awaitAnswer { reply -> reply.events.any { "fter the escape" in it.data } }
                }?.describe()
                gate.complete(Unit)
            }

            assertTrue(early != null, "the file's text stopped at the escape: ${answer.describe()}")
            assertEquals(arguments, talk.asked(answer).single().input, answer.describe())
        }
    }
}

/** A runtime whose one cell takes [steps] in order, whatever the script says. */
private class StepsRuntime(private val steps: List<CodeModeStep>) : NativeCodeModeLifecycle {
    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell = ScriptedCodeModeCell("write", ArrayDeque(steps))

    override fun close() = Unit
}
