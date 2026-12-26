package splice.codemode

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeToolException

/** Work past the sizes one script used to be held to: Codex 0.179 raised the pending calls and named the oversize. */
class NativeCodeModeBurstTest {
    @Test
    fun `one script can await more than a thousand tool calls at once`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val question = "text(await tools.Read({key: 'other'}));"
            val bystander = runtime.startSession("bystander", question, setOf("Read"))
            val waiting = (bystander.advance() as CodeModeStep.Calls).calls.single()
            val source = "const calls = Array.from({length: $CALLS}, (_, key) => tools.Read({key})); " +
                "const all = await Promise.all(calls); text(new Set(all).size + ' answers, last ' + all.at(-1));"
            val cell = runtime.startSession("burst", source, setOf("Read"))
            val issued = mutableListOf<CodeModeCall>()
            while (issued.size < CALLS) issued += (cell.advance() as CodeModeStep.Calls).calls

            val done = cell.advance(issued.map { CodeModeResult(it.id, it.arguments.toString()) })

            assertEquals("$CALLS answers, last {\"key\":${CALLS - 1}}", (done as CodeModeStep.Completed).output)
            val other = bystander.advance(listOf(CodeModeResult(waiting.id, "still connected")))
            assertEquals("still connected", (other as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `a script too large to send is refused by its size and the session stays open`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            runtime.startSession("large", "store('kept', 'yes');", emptySet()).advance()
            val oversized = "// " + "x".repeat(HOST_MESSAGE_BYTES)
            val refused = assertThrows(CodeModeToolException::class.java) {
                runBlocking { runtime.startSession("large", oversized, emptySet()).advance() }
            }
            assertTrue(
                Regex(
                    "code-mode execute request of \\d+ encoded bytes exceeds the gRPC message limit " +
                        "of 67108864 bytes",
                ).matches(refused.diagnostic),
                refused.diagnostic,
            )
            val after = runtime.startSession("large", "text(load('kept'));", emptySet()).advance()
            assertEquals("yes", (after as CodeModeStep.Completed).output)
        }
    }

    private companion object {
        const val CALLS = 1_500
        const val HOST_MESSAGE_BYTES = 64 * 1024 * 1024
    }
}
