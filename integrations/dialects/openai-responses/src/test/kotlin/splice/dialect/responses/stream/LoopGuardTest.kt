// NEW: LoopGuard — the identical-failed-call circuit breaker. The measured pathology (claudex
// 2026-07-26): the same Edit re-issued 89-101x against the harness staleness guard. Pinned: the
// directive arms at the 3rd identical failure, escalates at the 5th, resets on any success, changed
// arguments or a different error, treats key order as irrelevant, and never arms on unmarked
// (polling/flaky) results.
package splice.dialect.responses.stream

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.core.wire.AnthropicMessage
import splice.core.wire.ImageBlock
import splice.core.wire.TextBlock
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning
import splice.dialect.responses.reasoning.RequestEncryptedReasoning
import splice.dialect.responses.request.BuildOptions
import splice.dialect.responses.request.ModelIds
import splice.dialect.responses.request.ReasoningHandoff
import splice.dialect.responses.request.RequestedReasoning
import splice.dialect.responses.request.ResponsesRequestBuilder

private val CODEX = ResponsesQuirks(providerTag = "claudex", lite = ResponsesLiteQuirks())

private fun opts() = BuildOptions(
    compact = false,
    models = ModelIds(
        original = "claude-codex--gpt-5.6-sol",
        upstream = "gpt-5.6-sol",
    ),
    reasoning = RequestedReasoning(
        effort = null,
        summary = null,
        display = ReasoningDisplay.TEXT,
    ),
    handoff = ReasoningHandoff(
        replay = InjectPriorReasoning(false),
        includeEncrypted = RequestEncryptedReasoning(true),
        decode = { data ->
            buildJsonObject {
                put("type", JsonPrimitive("reasoning"))
                put("decoded", JsonPrimitive(data))
            }
        },
    ),
    sessionId = null,
)

class LoopGuardTest {

    private fun conversation(repeats: Int, input: String = """{"file_path":"/x"}""", idPrefix: String = "c"): String {
        val calls = StringBuilder()
        for (i in 1..repeats) {
            calls.append(
                """{"role":"assistant","content":[{"type":"tool_use","id":"$idPrefix$i","name":"Edit","input":""" +
                    """$input}]},""",
            )
            calls.append(
                """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$idPrefix$i",""" +
                    """"content":"<tool_use_error>File has been modified since read. Read it """ +
                    """again.</tool_use_error>"}]},""",
            )
        }
        return calls.toString().trimEnd(',')
    }

    private fun analyze(bodyJson: String) =
        LoopGuard.analyze(AnthropicParse.parseAnthropicBody(bodyJson).typed.messages)

    private fun body(tail: String) = """{
        "model":"claude-codex--gpt-5.6-sol","max_tokens":1024,"stream":true,
        "messages":[{"role":"user","content":"fix the file"},$tail]
    }"""

    @Test
    fun `two identical failures do not arm`() {
        assertTrue(analyze(body(conversation(2))).isEmpty())
    }

    @Test
    fun `third identical failure arms the directive on that result`() {
        val directives = analyze(body(conversation(3)))
        assertEquals(setOf("c3"), directives.keys)
        assertTrue(directives.getValue("c3").contains("loop-guard"))
        assertTrue(directives.getValue("c3").contains("3 times"))
    }

    @Test
    fun `fifth identical failure escalates to refusal`() {
        val directives = analyze(body(conversation(5)))
        assertTrue(directives.getValue("c5").contains("STOP"))
        assertTrue(directives.getValue("c3").contains("3 times"))
    }

    @Test
    fun `a success between failures resets the streak`() {
        val tail = conversation(2) + "," +
            """{"role":"assistant","content":[{"type":"tool_use","id":"ok1","name":"Edit","input":{"file_path":""" +
            """"/x"}}]},""" +
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"ok1","content":"The file has been """ +
            """updated successfully."}]},""" +
            conversation(2)
        assertTrue(analyze(body(tail)).isEmpty())
    }

    /** One `bun test` run that failed with [error], as Claude Code sends it back. */
    private fun testRun(id: String, error: String): String =
        """{"role":"assistant","content":[{"type":"tool_use","id":"$id","name":"Bash",""" +
            """"input":{"command":"bun test"}}]},""" +
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$id",""" +
            """"content":"$error","is_error":true}]}"""

    /** One successful Edit, the model changing a file between runs. */
    private fun edit(id: String): String =
        """{"role":"assistant","content":[{"type":"tool_use","id":"$id","name":"Edit",""" +
            """"input":{"file_path":"/src/a.ts"}}]},""" +
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$id",""" +
            """"content":"The file has been updated successfully."}]}"""

    @Test
    fun `a re-run that fails with a different error each time never arms`() {
        val tail = (1..5).joinToString(",") { testRun("t$it", "1 fail: expected $it") }
        assertTrue(analyze(body(tail)).isEmpty())
    }

    @Test
    fun `an edit between identical failures of the same command resets the streak`() {
        val tail = (1..5).joinToString(",") { testRun("t$it", "1 fail: expected 2") + "," + edit("e$it") }
        assertTrue(analyze(body(tail)).isEmpty())
    }

    @Test
    fun `changed arguments start a separate streak`() {
        val tail = conversation(2, """{"file_path":"/a"}""") + "," + conversation(2, """{"file_path":"/b"}""")
        assertTrue(analyze(body(tail)).isEmpty())
    }

    @Test
    fun `argument key order is irrelevant to the streak`() {
        val tail = conversation(2, """{"file_path":"/x","replace_all":false}""") + "," +
            conversation(1, """{"replace_all":false,"file_path":"/x"}""", idPrefix = "r")
        val directives = analyze(body(tail))
        assertEquals(setOf("r1"), directives.keys)
    }

    @Test
    fun `unmarked results never arm (polling and flaky tools)`() {
        val calls = StringBuilder()
        for (i in 1..6) {
            calls.append(
                """{"role":"assistant","content":[""" +
                    """{"type":"tool_use","id":"p$i","name":"TaskOutput","input":{"task_id":"t"}}]},""",
            )
            calls.append(
                """{"role":"user","content":[""" +
                    """{"type":"tool_result","tool_use_id":"p$i","content":""" +
                    """"<retrieval_status>timeout</retrieval_status>"}]},""",
            )
        }
        assertTrue(analyze(body(calls.toString().trimEnd(','))).isEmpty())
    }

    @Test
    fun `the directive rides the wire ahead of the error text`() {
        val parsed = AnthropicParse.parseAnthropicBody(body(conversation(3)))
        val built = ResponsesRequestBuilder(CODEX).build(
            parsed.typed,
            parsed.raw,
            opts(),
        )
        val outputs = built.req["input"]!!.jsonArray
            .map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "function_call_output" }
            .map { it["output"]!!.jsonPrimitive.content }
        assertEquals(3, outputs.size)
        assertFalse(outputs[0].contains("loop-guard"))
        assertFalse(outputs[1].contains("loop-guard"))
        assertTrue(outputs[2].startsWith("[splice loop-guard]"))
        assertTrue(outputs[2].contains("File has been modified since read."))
    }

    // CX-11: the structured signal. <tool_use_error> is a Claude Code formatting detail with no
    // canary; is_error is Anthropic's documented field. Both must arm the guard, so a wording
    // change upstream cannot silently disarm the circuit breaker.
    private fun structured(repeats: Int, isError: Boolean, idPrefix: String = "s"): String {
        val calls = StringBuilder()
        for (i in 1..repeats) {
            calls.append(
                """{"role":"assistant","content":[{"type":"tool_use","id":"$idPrefix$i","name":"Edit",""" +
                    """"input":{"file_path":"/x"}}]},""",
            )
            calls.append(
                """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$idPrefix$i",""" +
                    """"content":"File has been modified since read.","is_error":$isError}]},""",
            )
        }
        return calls.toString().trimEnd(',')
    }

    @Test
    fun `is_error arms the guard with no marker text present`() {
        val directives = analyze(body(structured(3, isError = true)))
        assertEquals(setOf("s3"), directives.keys)
        assertTrue(directives.getValue("s3").contains("3 times"))
    }

    @Test
    fun `is_error false never arms even on identical repeats`() {
        assertTrue(analyze(body(structured(5, isError = false))).isEmpty())
    }

    @Test
    fun `is_error false wins over a marker the tool output happens to contain`() {
        // A tool whose OUTPUT quotes the marker (a grep hit, a test log) is not a failed call.
        // The client's structured verdict is authoritative; the string is only the fallback.
        val calls = StringBuilder()
        for (i in 1..3) {
            calls.append(
                """{"role":"assistant","content":[{"type":"tool_use","id":"q$i","name":"Bash",""" +
                    """"input":{"cmd":"grep tool_use_error"}}]},""",
            )
            calls.append(
                """{"role":"user","content":[{"type":"tool_result","tool_use_id":"q$i",""" +
                    """"content":"<tool_use_error>matched in log</tool_use_error>","is_error":false}]},""",
            )
        }
        assertTrue(analyze(body(calls.toString().trimEnd(','))).isEmpty())
    }

    @Test
    fun `the marker still arms the guard when is_error is absent`() {
        // The fallback stays live: a client that never sends is_error is unaffected by CX-11.
        assertEquals(setOf("c3"), analyze(body(conversation(3))).keys)
    }

    @Test
    fun `a marker split around media matches the whole error and an explicit success clears the run`() {
        val tail = "x".repeat(16_384)
        val error = "<tool_use_error>$tail"
        val whole = listOf(TextBlock(error))
        val split = listOf(TextBlock("<tool_use_"), ImageBlock(), TextBlock("error>$tail"))
        val results = listOf(
            ToolResultBlock("1", whole),
            ToolResultBlock("2", split),
            ToolResultBlock("3", split, isError = false),
            ToolResultBlock("4", whole),
            ToolResultBlock("5", whole),
            ToolResultBlock("6", listOf(TextBlock(error + "different"))),
            ToolResultBlock("7", split),
            ToolResultBlock("8", whole),
            ToolResultBlock("9", split),
        )
        val messages = results.flatMap { result ->
            val call = ToolUseBlock(result.toolUseId, "Read", buildJsonObject { put("path", "/x") })
            listOf(AnthropicMessage("assistant", listOf(call)), AnthropicMessage("user", listOf(result)))
        }
        assertEquals(setOf("9"), LoopGuard.analyze(messages).keys)
    }

    @Test
    fun `quirk off restores plain passthrough`() {
        val parsed = AnthropicParse.parseAnthropicBody(body(conversation(4)))
        val built = ResponsesRequestBuilder(CODEX.copy(roundTrip = CODEX.roundTrip.copy(loopGuard = false))).build(
            parsed.typed,
            parsed.raw,
            opts(),
        )
        val text = built.req["input"]!!.jsonArray.toString()
        assertFalse(text.contains("loop-guard"))
    }
}

// DR-95 (codex adjudication): tool input is untrusted and kotlinx exposes no max-depth knob, so
// LoopGuard's canonicalization — a recursive rebuild plus toString of the result — was the one
// unbounded walk over client-authored JSON; a deep enough input StackOverflowError'd outside every
// sanctioned catch. Wire types are constructed DIRECTLY here: routing through AnthropicParse (the
// sibling class's helpers) would measure the kotlinx parser's own recursion, not sortKeys.
class LoopGuardDepthTest {

    @Test
    fun `deeply nested tool input cannot blow the canonicalization`() {
        var deep: JsonElement = JsonPrimitive(1)
        repeat(60_000) {
            val inner = deep
            deep = buildJsonObject { put("k", inner) }
        }
        val input = buildJsonObject {
            put("path", "/tmp/x")
            put("payload", deep)
        }
        val messages = (1..3).flatMap { i ->
            listOf(
                AnthropicMessage("assistant", listOf(ToolUseBlock("t$i", "edit", input))),
                AnthropicMessage(
                    "user",
                    listOf(
                        ToolResultBlock(
                            "t$i",
                            listOf(TextBlock("File has been modified since read")),
                            isError = true,
                        ),
                    ),
                ),
            )
        }
        // Identical deep spam must still share a canonical: the third failure arms the guard.
        assertEquals(setOf("t3"), LoopGuard.analyze(messages).keys)
    }
}
