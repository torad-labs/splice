package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome
import splice.core.util.JsonScalars
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep
import splice.upstream.sse.CustomToolSource
import splice.upstream.sse.WireSink

/** A model that calls a tool it was never given reads that in the call's output, as in Codex, and its turn goes on. */
class CodeModeUnknownToolTest : CodeModeResponseBatchSupport() {
    @Test
    fun `a call to a tool the model was not given is answered and nothing runs`() = runTest {
        for (streamed in listOf(false, true)) {
            val runtime = ScriptedRuntime(ArrayDeque())
            val patch = outer("patch-$streamed", "*** Begin Patch", name = "apply_patch")
            val post = Post(listOf(patch), streamed)
            assertTrue(run(runtime, post) is TurnOutcome.Success)
            assertEquals(listOf("apply_patch" to "*** Begin Patch"), post.asked())
            assertEquals(mapOf(patch.callId to "unsupported custom tool call: apply_patch"), post.answers())
            assertEquals(0, runtime.starts)
        }
    }

    @Test
    fun `a script beside the unknown call still runs`() = runTest {
        val first = firstCall()
        val patch = outer("patch", "*** Begin Patch", name = "apply_patch")
        val post = Post(listOf(first, patch), streamed = true)
        assertTrue(run(Host(callback = false), post) is TurnOutcome.Success)
        assertEquals("unsupported custom tool call: apply_patch", post.answers()[patch.callId])
        assertTrue("first-output" in post.answers().getValue(first.callId), post.answers().toString())
    }

    @Test
    fun `the answer names the call as the model wrote it`() = runTest {
        val foreign = inNamespace("exec-call", "web")
        val known = inNamespace("known", "functions")
        val refused = Post(listOf(foreign), streamed = false)
        run(ScriptedRuntime(ArrayDeque()), refused)
        assertEquals("unsupported custom tool call: webexec", refused.answers()["exec-call"])
        val ran = Post(listOf(known), streamed = false)
        run(ScriptedRuntime(ArrayDeque(listOf(CodeModeStep.Completed("ran")))), ran)
        assertTrue("ran" in ran.answers().getValue("known"), ran.answers().toString())
    }

    private fun inNamespace(callId: String, namespace: String): GatewayCustomCall {
        val call = outer(callId)
        return call.copy(raw = JsonObject(call.raw + ("namespace" to JsonPrimitive(namespace))))
    }

    private suspend fun run(runtime: CodeModeRuntime, post: Post): TurnOutcome {
        val owner = turn(sessionId = "session-${post.hashCode()}").copy(conversationKey = "unknown-${post.hashCode()}")
        val manager = bridge(runtime)
        return try {
            manager.interceptor(owner, disableParallel = false).intercept(BASE_REQUEST, RecordingSink(), post).turn()
        } finally {
            manager.onHeadStop()
        }
    }

    /** The model's first answer makes [calls]; its second, once they are answered, ends the turn. */
    private inner class Post(
        private val calls: List<GatewayCustomCall>,
        private val streamed: Boolean,
    ) : RedirectableRoundPost {
        private val bodies = mutableListOf<List<JsonObject>>()

        fun asked(): List<Pair<String?, String?>> = bodies.last()
            .filter { JsonScalars.str(it, "type") == "custom_tool_call" }
            .map { JsonScalars.str(it, "name") to JsonScalars.str(it, "input") }

        fun answers(): Map<String, String> {
            val outputs = bodies.last().filter { JsonScalars.str(it, "type") == "custom_tool_call_output" }
            val answers = outputs.associate {
                JsonScalars.strOrEmpty(it["call_id"]) to (JsonScalars.str(it, "output") ?: "${it["output"]}")
            }
            assertEquals(outputs.size, answers.size, "each call is answered once: $outputs")
            return answers
        }

        override suspend fun invoke(bodyJson: String): RoundResult = error("redirect required")

        override suspend fun into(bodyJson: String, sink: WireSink): RoundResult {
            bodies += Json.parseToJsonElement(bodyJson).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
            if (bodies.size > 1) return RoundResult.Outcome(completedOutcome())
            if (streamed) {
                calls.forEachIndexed { index, call ->
                    sink.customToolSource(CustomToolSource.Started(call.copy(input = "")))
                    sink.customToolSource(CustomToolSource.Completed(call, batch(calls.take(index + 1))))
                }
                sink.customToolSource(CustomToolSource.Terminal)
            }
            return RoundResult.Outcome(batch(calls))
        }
    }
}
