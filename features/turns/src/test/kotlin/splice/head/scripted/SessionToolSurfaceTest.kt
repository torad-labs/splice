package splice.head.scripted

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.util.JsonScalars
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.tools.ToolDeferralPolicy
import splice.head.HeadDeps
import splice.head.TestResponsesProvider
import java.nio.file.Path

private const val SESSION = "enrolled"
private const val DENIED = "Tool 'Write' is disallowed by active session tool-surface policy."
private const val INVALID = "invalid_request_error"
private const val API_ERROR = "api_error"
private const val OK = 200
private const val BAD_REQUEST = 400
private const val WITH_TWO_EXCHANGES = 5
private const val TOOLS = """"tools":[{"name":"Write","input_schema":{"type":"object"}}]"""
private const val USE = "tool_use"
private const val CALL_ID = "hidden-call"
private const val ARGUMENT = "hidden-argument"

class SessionToolSurfaceTest {
    private fun sessions(
        mode: DisallowedToolCallMode = DisallowedToolCallMode.REFUSE,
        events: ToolSurfaceEventSink? = null,
    ): HeadDeps.SessionSeams {
        val policy = ToolSurfacePolicy(
            denyTools = listOf("Write"),
            compactToolResults = true,
            disallowedCallMode = mode,
        )
        return HeadDeps.SessionSeams(policyResolver = SessionPolicy(SESSION, policy, events))
    }

    @Test
    fun `only bound sessions are shaped even with an unrelated private header`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions()) {
            val client = anthropic().client
            val extra = json(
                """{$TOOLS,"tool_choice":{"type":"auto"},"messages":[
                   {"role":"user","content":[{"type":"tool_result","tool_use_id":"t","content":"a    b"}]}]}""",
            )
            val request = ClientRequest(extra = extra, session = SESSION)
            provider.script(reply { anthropicAnswer("ok") }, reply { anthropicAnswer("ok") })
            client.send(request.copy(session = "ordinary"))
            client.send(request.copy(headers = mapOf("x-splice-private" to "invalid")))
            val plain = json(provider.requests.first().body)
            val gated = json(provider.requests.last().body)
            assertEquals(extra["tools"], plain["tools"])
            assertEquals(extra["messages"], plain["messages"])
            assertFalse("tools" in gated || "tool_choice" in gated, gated.toString())
            assertTrue("a b" in gated.toString(), gated.toString())
        }
    }

    @Test
    fun `enrollment evidence includes the declaration counts and the denied call mode`(@TempDir tmp: Path) = runTest {
        val evidence = object : ToolSurfaceEventSink {
            var applied: ToolSurfaceTurnMetrics? = null
            var blocked: DisallowedToolCallMode? = null

            override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
                applied = metrics
            }

            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                blocked = mode
            }
        }
        withScriptedHeads(tmp, sessions = sessions(events = evidence)) {
            val client = anthropic().client
            provider.script(blocked())
            val answer = client.send(ClientRequest(session = SESSION, extra = json("""{$TOOLS}""")))
            refused(answer, stream = true)
            assertEquals(ToolSurfaceTurnMetrics("session-policy", 1, 1), evidence.applied)
            assertEquals(DisallowedToolCallMode.REFUSE, evidence.blocked)
        }
    }

    @Test
    fun `a denied forced choice or any without tools is refused before dispatch`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions()) {
            val client = anthropic().client
            for (choice in listOf("""{"type":"tool","name":"Write"}""", """{"type":"any"}""")) {
                val extra = json("""{$TOOLS,"tool_choice":$choice}""")
                val answer = client.send(ClientRequest(session = SESSION, extra = extra))
                assertEquals(BAD_REQUEST, answer.status, answer.describe())
                assertEquals(INVALID, answer.error?.type)
                assertEquals("false", answer.shouldRetry)
            }
            assertTrue(provider.requests.isEmpty())
        }
    }

    @Test
    fun `a deny-only session rejects Anthropic MCP expansion before dispatch`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions()) {
            val client = anthropic().client
            for (extra in listOf(
                """{"mcp_servers":[{"name":"remote","type":"url","url":"https://example.invalid"}]}""",
                """{"tools":[{"type":"mcp_toolset","mcp_server_name":"remote"}]}""",
            )) {
                val answer = client.send(ClientRequest(session = SESSION, extra = json(extra)))
                assertEquals(BAD_REQUEST, answer.status, answer.describe())
                assertEquals(INVALID, answer.error?.type)
                assertTrue("is disallowed under active session tool-surface policy" in answer.error?.message.orEmpty())
                assertEquals("false", answer.shouldRetry)
            }
            assertTrue(provider.requests.isEmpty())
        }
    }

    @Test
    fun `a denied native or raw block ends in error without exposing its id or deltas`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions()) {
            val client = anthropic().client
            for (stream in listOf(true, false)) {
                for (type in listOf(USE, "server_tool_use", "mcp_tool_use")) {
                    provider.script(blocked(type))
                    val answer = client.send(ClientRequest(session = SESSION, stream = stream, text = type))
                    refused(answer, stream)
                }
            }
        }
    }

    @Test
    fun `a hidden tool is answered with an error and the recovered answer is the only one shown`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
            val client = anthropic().client
            for (stream in listOf(true, false)) {
                provider.script(blocked(), reply { anthropicAnswer("recovered") })
                val answer = client.send(ClientRequest(session = SESSION, stream = stream))
                assertHidden(answer)
                assertRecovered(answer, stream)
                val request = json(provider.requests.last().body)
                val history = request.getValue("messages").jsonArray
                val result = history.last().jsonObject.getValue("content").jsonArray.single().jsonObject
                assertEquals("tool_result", JsonScalars.str(result, "type"))
                assertEquals(CALL_ID, JsonScalars.str(result, "tool_use_id"))
                assertEquals("true", JsonScalars.str(result, "is_error"))
                assertEquals(DENIED, JsonScalars.str(result, "content"))
            }
        }
    }

    @Test
    fun `a translated call is answered in the provider dialect and the client sees only recovery`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
            val client = chat().client
            val rejected = reply {
                val function = """{"name":"Write","arguments":"{}"}"""
                val call = """{"index":0,"id":"$CALL_ID","type":"function","function":$function}"""
                event("""{"choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[$call]}}]}""")
                chatEnd("tool_calls")
            }
            provider.script(rejected, reply { chatAnswer("recovered") })
            val answer = client.send(ClientRequest(session = SESSION, extra = json("""{$TOOLS}""")))
            assertHidden(answer)
            assertEquals("recovered", answer.text, answer.describe())
            val request = json(provider.requests.last().body)
            assertFalse("tools" in request, request.toString())
            val result = request.getValue("messages").jsonArray.last().jsonObject
            assertEquals("tool", JsonScalars.str(result, "role"))
            assertEquals(CALL_ID, JsonScalars.str(result, "tool_call_id"))
            assertTrue(DENIED in result.toString(), result.toString())
        }
    }

    @Test
    fun `a third denied round fails closed on either transport`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
            val client = anthropic().client
            for (stream in listOf(true, false)) {
                provider.script(blocked(), blocked(), blocked(), reply { anthropicAnswer("unbounded") })
                val answer = client.send(ClientRequest(session = SESSION, stream = stream))
                refused(answer, stream)
                val history = json(provider.requests.last().body).getValue("messages").jsonArray
                assertEquals(WITH_TWO_EXCHANGES, history.size, "the original user plus two denied exchanges")
            }
        }
    }

    @Test
    fun `text already shown is followed by a policy error instead of a tool`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
            val client = anthropic().client
            provider.script(blocked(preface = true))
            val answer = client.send(ClientRequest(session = SESSION))
            assertHidden(answer)
            assertEquals("starting[tool_policy_error] $DENIED", answer.text, answer.describe())
            assertTrue(answer.completed)
            assertFalse(answer.stopReason == USE)
        }
    }

    @Test
    fun `a closed hidden call cannot turn a provider error or EOF into tool use`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, sessions = sessions()) {
            val client = anthropic().client
            for (reported in listOf(true, false)) {
                val interrupted = blocked(preface = true) { index ->
                    event("""{"type":"content_block_stop","index":$index}""", "content_block_stop")
                    if (reported) anthropicError(API_ERROR, "Internal")
                }
                provider.script(interrupted)
                val answer = client.send(ClientRequest(session = SESSION))
                assertHidden(answer)
                assertTrue(answer.contentBeforeError, answer.describe())
                val expected = if (reported) API_ERROR else "overloaded_error"
                assertEquals(expected, answer.error?.type, answer.describe())
                assertFalse(answer.shouldRetry == "false", answer.describe())
                assertFalse(answer.stopReason == USE || answer.completed, answer.describe())
            }
        }
    }

    @Nested
    inner class MixedHandoffs {
        private val denied = """{"type":"custom_tool_call","call_id":"$CALL_ID","name":"Write","input":"$ARGUMENT"}"""

        private fun mixed(allowed: String) = reply {
            val response = """{"id":"resp_mixed","status":"completed","output":[$denied,$allowed]}"""
            event("""{"type":"response.completed","response":$response}""")
        }

        @Test
        fun `an allowed custom call still reaches the direct head's unsupported-call boundary`(
            @TempDir tmp: Path,
        ) = runTest {
            withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
                val client = responses().client
                provider.script(mixed("""{"type":"custom_tool_call","call_id":"ok","name":"Read","input":"x"}"""))
                val answer = client.send(ClientRequest(session = SESSION))
                assertHidden(answer)
                assertTrue("cannot translate" in answer.error?.message.orEmpty(), answer.describe())
                assertFalse(answer.completed)
            }
        }

        @Test
        fun `an allowed search alongside a denied custom call still gets its result`(@TempDir tmp: Path) = runTest {
            withScriptedHeads(tmp, sessions = sessions(DisallowedToolCallMode.RETURN_TOOL_ERROR)) {
                val head = custom("search") { tuning, log ->
                    val lite = ResponsesLiteQuirks(responsesLiteModelRegex = Regex(".+"))
                    val quirks = ResponsesQuirks(tuning.key, lite = lite)
                        .withToolSurfaceToml(ToolDeferralPolicy(minDeferred = 1))
                    val reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed")
                    TestResponsesProvider(tuning, reasoning, quirks, log = log)
                }
                val search = """{"type":"tool_search_call","call_id":"find","arguments":{"query":"lookup"}}"""
                provider.script(mixed(search), reply { responsesAnswer("found") })
                val tools = json("""{"tools":[{"name":"Read"},{"name":"mcp__test__lookup"}]}""")
                val answer = head.client.send(ClientRequest(session = SESSION, extra = tools))
                assertHidden(answer)
                assertTrue("found" in answer.text, answer.describe())
                val sent = provider.requests.last().body
                assertTrue("tool_search_output" in sent && "mcp__test__lookup" in sent, sent)
                assertFalse(CALL_ID in sent || ARGUMENT in sent, sent)
            }
        }
    }

    /** A call of the denied tool, in the block after the text one when [preface] says something first. [end] is told
     *  the call's own index. */
    private fun blocked(
        type: String = USE,
        preface: Boolean = false,
        end: AnthropicFrames.(index: Int) -> Unit = { index -> anthropicEnd(USE, index) },
    ) = reply {
        val index = if (preface) 1 else 0
        if (preface) {
            anthropicStart()
            anthropicText("starting")
            event("""{"type":"content_block_stop","index":0}""", "content_block_stop")
        } else {
            event("""{"type":"message_start","message":{"usage":{"input_tokens":3}}}""", "message_start")
        }
        val block = """{"type":"$type","id":"$CALL_ID","name":"Write","input":{}}"""
        event("""{"type":"content_block_start","index":$index,"content_block":$block}""", "content_block_start")
        val delta = """{"type":"input_json_delta","partial_json":"{\"key\":\"$ARGUMENT\"}"}"""
        event("""{"type":"content_block_delta","index":$index,"delta":$delta}""", "content_block_delta")
        end(index)
    }

    private fun refused(answer: ClientAnswer, stream: Boolean) {
        assertHidden(answer)
        assertEquals(INVALID, answer.error?.type, answer.describe())
        if (stream) {
            assertTrue(answer.events.any { it.name == "error" }, answer.describe())
        } else {
            assertEquals(BAD_REQUEST, answer.status, answer.describe())
        }
        assertFalse(answer.completed)
    }

    /** The recovered answer whole, ended cleanly, and nothing beside it. */
    private fun assertRecovered(answer: ClientAnswer, stream: Boolean) {
        assertEquals(OK, answer.status, answer.describe())
        assertNull(answer.error, answer.describe())
        if (stream) {
            assertEquals("recovered", answer.text, answer.describe())
            assertTrue(answer.completed, answer.describe())
            assertEquals("end_turn", answer.stopReason, answer.describe())
        } else {
            val message = json(answer.body)
            val shown = message.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals(
                listOf("text" to "recovered"),
                shown.map { JsonScalars.str(it, "type") to JsonScalars.str(it, "text") },
                answer.describe(),
            )
            assertEquals("end_turn", JsonScalars.str(message, "stop_reason"), answer.describe())
        }
    }

    private fun assertHidden(answer: ClientAnswer) {
        val wire = answer.body + answer.events.joinToString { it.data }
        assertFalse(CALL_ID in wire || ARGUMENT in wire, wire)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
