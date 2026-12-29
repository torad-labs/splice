package splice.head.scripted

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ToolSurfacePolicy
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.tools.ToolDeferralPolicy
import splice.head.HeadDeps
import splice.head.TestResponsesProvider
import java.nio.file.Path

private const val SESSION = "enrolled"
private const val DENIED = "Tool 'Write' is disallowed by active session tool-surface policy."
private const val SEARCH_OUTPUT = "tool_search_output"

/** The denied call, its correction and the search: what the provider was sent before the second denied call. */
private const val UP_TO_THE_SEARCH = 3

/** A denied tool call on a translated head, after a tool search already continued the turn. */
class ToolErrorAfterSearchTest {
    @Test
    fun `a call denied after a search never sends a request that lost the search result`(
        @TempDir tmp: Path,
    ) = runTest {
        val policy = ToolSurfacePolicy(
            denyTools = listOf("Write"),
            compactToolResults = true,
            disallowedCallMode = DisallowedToolCallMode.RETURN_TOOL_ERROR,
        )
        val sessions = HeadDeps.SessionSeams(policyResolver = SessionPolicy(SESSION, policy))
        withScriptedHeads(tmp, sessions = sessions) {
            val head = custom("search") { tuning, log ->
                val lite = ResponsesLiteQuirks(responsesLiteModelRegex = Regex(".+"))
                val quirks = ResponsesQuirks(tuning.key, lite = lite)
                    .withToolSurfaceToml(ToolDeferralPolicy(minDeferred = 1))
                val reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed")
                TestResponsesProvider(tuning, reasoning, quirks, log = log)
            }
            val searched = reply {
                val search = """{"type":"tool_search_call","call_id":"find","arguments":{"query":"lookup"}}"""
                val response = """{"id":"resp_search","status":"completed","output":[$search]}"""
                event("""{"type":"response.completed","response":$response}""")
            }
            provider.script(denied("first-call"), searched, denied("second-call"), reply { responsesAnswer("after") })
            val tools = Json.parseToJsonElement("""{"tools":[{"name":"Read"},{"name":"mcp__test__lookup"}]}""")

            val answer = head.client.send(ClientRequest(session = SESSION, extra = tools.jsonObject))

            val sent = provider.requests.map { it.body }
            assertTrue(SEARCH_OUTPUT in sent[UP_TO_THE_SEARCH - 1], "the search continued the turn: ${sent.last()}")
            sent.drop(UP_TO_THE_SEARCH).forEach { later ->
                assertTrue(SEARCH_OUTPUT in later, "a request after the search dropped its result: $later")
            }
            assertEquals(UP_TO_THE_SEARCH, sent.size, "the second denied call is explained, not replayed")
            assertEquals("[tool_policy_error] $DENIED", answer.text, answer.describe())
            assertTrue(answer.completed, answer.describe())
            val wire = answer.body + answer.events.joinToString { it.data }
            assertFalse("first-call" in wire || "second-call" in wire, wire)
        }
    }

    private fun denied(id: String) = reply {
        event("""{"type":"response.created","response":{"id":"resp_$id","status":"in_progress","output":[]}}""")
        val call = """{"type":"function_call","call_id":"$id","name":"Write"}"""
        event("""{"type":"response.output_item.added","output_index":0,"item":$call}""")
        event("""{"type":"response.function_call_arguments.delta","output_index":0,"delta":"{}"}""")
        event("""{"type":"response.function_call_arguments.done","output_index":0}""")
        event("""{"type":"response.output_item.done","output_index":0}""")
        val usage = """{"input_tokens":12,"output_tokens":5}"""
        val completed = """{"id":"resp_$id","status":"completed","output":[],"usage":$usage}"""
        event("""{"type":"response.completed","response":$completed}""")
    }
}
