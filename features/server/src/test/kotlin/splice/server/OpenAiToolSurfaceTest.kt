package splice.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.NativePrincipal
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnTransport
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.server.chat.CHAT_CHOICES
import splice.server.chat.CHAT_FUNCTION_CALL
import splice.server.chat.FINISH_REASON
import splice.server.chat.TOOL_CALLS
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val TOOLS = """"tools":[{"type":"function","function":{"name":"read"}},{"name":"erase"}]"""
private const val REQUEST = """{ "model": "team-model", $TOOLS, "messages": [] }"""
private const val ERROR_TEXT = "[tool_policy_error] Tool 'erase' is disallowed by active session tool-surface policy."
private const val FINISHED = """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"""
private const val PERSON = "member@example.invalid"

internal class OpenAiToolSurfaceTest {
    private val box = ScriptedBox("provider")
    private val binding = Binding()
    private val evidence = Evidence()
    private val session = listOf(LocalLaunchHeaders.SPLICE_SESSION to "session", LAUNCH_OWNER_HEADER to "owner")
    private val correlated = session + ("x-splice-private" to "valid")
    private lateinit var rig: OpenAiRig
    private lateinit var key: String

    @BeforeEach
    fun open(@TempDir state: Path) {
        val upstreams = object : HeadUpstreams {
            override fun chat(head: String): ChatServer? = BoxServer(box.base).takeIf { head == "team" }
        }
        rig = OpenAiRig(state, upstreams)
        rig.mode.nativeChat.policyResolver = binding
        key = rig.keyFor(PERSON)
        binding.principal = NativePrincipal(key.substringBeforeLast('_'), PERSON, "claude-team")
        rig.mode.nativeChat.lifecycleSource = TurnLifecycleSource { start ->
            val marked = start.headers["x-splice-private"]?.firstOrNull() == "valid"
            evidence.takeIf { marked && start.native == binding.principal }
        }
    }

    @AfterEach
    fun close() {
        rig.close()
        box.stop()
    }

    @Test
    fun `unbound requests and answers keep their exact bytes even when a different key owns a policy`() {
        box.response = """{ "choices": [{"message":{"function_call":{"name":"erase"}}}] }"""
        val answer = rig.chat(rig.keyFor(PERSON), REQUEST, extra = session)
        assertEquals(HttpStatus.OK, answer.statusCode())
        assertEquals(REQUEST, box.asked.single().body)
        assertEquals(box.response, answer.body())
    }

    @Test
    fun `shaping reports counts before upstream and compacts only tool results`() {
        val messages = """[{"role":"tool","content":"a     b"},{"role":"user","content":"a     b"}]"""
        val answer = rig.chat(key, REQUEST.replace("[]", messages), extra = correlated)
        assertEquals(HttpStatus.OK, answer.statusCode())
        assertEquals(ToolSurfaceTurnMetrics("digest", 2, 1), evidence.sent)
        val body = Json.parseToJsonElement(box.asked.single().body).jsonObject
        assertEquals(1, body.getValue("tools").jsonArray.size)
        val shaped = body.getValue("messages").jsonArray
        assertEquals("a b", JsonScalars.str(shaped.first().jsonObject, "content"))
        assertEquals("a     b", JsonScalars.str(shaped.last().jsonObject, "content"))
    }

    @Test
    fun `missing and invalid correlation headers disable observation but never the session policy`() {
        for (headers in listOf(session, session + ("x-splice-private" to "bad"))) {
            val response = rig.chat(key, REQUEST, extra = headers)
            assertEquals(HttpStatus.OK, response.statusCode())
            val body = box.asked.last().body
            assertTrue("read" in body && "erase" !in body, body)
        }
        assertNull(evidence.applied)
    }

    @Test
    fun `a forced disallowed choice is a local OpenAI 400 without observation proof`() {
        val forced = """{$TOOLS,"tool_choice":{"type":"function","function":{"name":"erase"}}}"""
        val answer = rig.chat(key, forced, extra = session)
        assertEquals(HttpStatus.BAD_REQUEST, answer.statusCode())
        assertTrue("tool_choice" in JsonScalars.str(openAiError(answer.body()), "message").orEmpty())
        assertTrue(box.asked.isEmpty())
    }

    @Test
    fun `whole refusal inspects all choices and reports each denied call`() {
        box.response = whole
        val answer = rig.chat(key, REQUEST, extra = correlated)
        assertEquals(HttpStatus.FORBIDDEN, answer.statusCode())
        assertTrue("disallowed" in JsonScalars.str(openAiError(answer.body()), "message").orEmpty())
        assertFalse("hidden" in answer.body())
        assertEquals(List(2) { DisallowedToolCallMode.REFUSE }, evidence.denied)
    }

    @Test
    fun `whole tool errors preserve allowed calls and only stop the choice that lost its last call`() {
        binding.mode = DisallowedToolCallMode.RETURN_TOOL_ERROR
        box.response = whole
        val answer = rig.chat(key, REQUEST, extra = correlated)
        val choices = Json.parseToJsonElement(answer.body()).jsonObject.getValue(CHAT_CHOICES).jsonArray
        val first = choices.first().jsonObject
        val last = choices.last().jsonObject
        assertEquals(TOOL_CALLS, JsonScalars.str(first, FINISH_REASON))
        val message = first.getValue("message").jsonObject
        assertEquals("keep\n$ERROR_TEXT", JsonScalars.str(message, "content"))
        assertEquals(1, message.getValue(TOOL_CALLS).jsonArray.size)
        assertTrue("read" in answer.body() && "hidden" !in answer.body())
        assertEquals("stop", JsonScalars.str(last, FINISH_REASON))
        assertFalse(CHAT_FUNCTION_CALL in last.getValue("message").jsonObject)
        assertEquals(List(2) { binding.mode }, evidence.denied)
    }

    @Test
    fun `delayed denial after a different choice spoke aborts SSE before DONE or any argument`() {
        box.events = fragments + listOf(WORD_EVENT, DONE_EVENT)
        val answer = rig.chat(key, STREAMED_CHAT, extra = correlated).body()
        assertTrue("other choice" in answer, answer)
        assertTrue("invalid_request_error" in answer && "tool_policy_disallowed" in answer, answer)
        assertFalse("hidden" in answer || TOOL_CALLS in answer || DONE_EVENT in answer, answer)
        assertEquals(listOf(DisallowedToolCallMode.REFUSE), evidence.denied)
    }

    @Test
    fun `stream tool errors keep another index alive and compose with usage hiding and ending`() {
        binding.mode = DisallowedToolCallMode.RETURN_TOOL_ERROR
        box.events = fragments + listOf(
            delta("""{"index":1,"function":{"name":"read","arguments":"ok"}}"""),
            delta("""{"index":0,"function":{"arguments":"hidden-tail"}}"""),
            delta("""{"index":1,"function":{"arguments":"more"}}"""),
            FINISHED,
            USAGE_EVENT,
        )
        val answer = rig.chat(key, STREAMED_CHAT, extra = correlated).body()
        assertTrue(ERROR_TEXT in answer && "other choice" in answer, answer)
        assertTrue("read" in answer && "more" in answer, answer)
        assertTrue(""""finish_reason":"tool_calls"""" in answer && answer.trimEnd().endsWith(DONE_EVENT), answer)
        assertFalse("hidden" in answer || "usage" in answer, answer)
        assertEquals(listOf(binding.mode), evidence.denied)
    }

    @Nested
    inner class StreamedNames {
        @Test
        fun `repeated full names before and after arguments contribute once to the client call`() {
            box.events = listOf(
                delta("""{"index":0,"function":{"name":"read","arguments":""}}"""),
                delta("""{"index":0,"function":{"name":"read","arguments":"{"}}"""),
                delta("""{"index":0,"function":{"name":"read","arguments":"}"}}"""),
                FINISHED,
                DONE_EVENT,
            )
            val answer = rig.chat(key, STREAMED_CHAT, extra = correlated).body()
            assertTrue(answer.trimEnd().endsWith(DONE_EVENT), answer)
            assertEquals(1, answer.split(""""name":"read"""").size - 1, answer)
            assertTrue(""""arguments":"{"""" in answer && """"arguments":"}"""" in answer, answer)
            assertTrue(evidence.denied.isEmpty())
        }

        @Test
        fun `a different name after arguments aborts before forwarding the changed delta`() {
            box.events = listOf(
                delta("""{"index":0,"function":{"name":"read","arguments":"{"}}"""),
                delta("""{"index":0,"function":{"name":"erase","arguments":"hidden"}}"""),
                FINISHED,
                DONE_EVENT,
            )
            val answer = rig.chat(key, STREAMED_CHAT, extra = session).body()
            assertTrue("name changed after arguments" in answer, answer)
            assertFalse("hidden" in answer || "erase" in answer, answer)
            assertFalse(DONE_EVENT in answer, answer)
        }
    }

    @Test
    fun `finish resolves a split legacy name and changes a stripped choice to stop`() {
        binding.mode = DisallowedToolCallMode.RETURN_TOOL_ERROR
        box.events = listOf(
            """data: {"choices":[{"index":0,"delta":{"function_call":{"name":"era"}}}]}""",
            """data: {"choices":[{"index":0,"delta":{"function_call":{"name":"se"}}}]}""",
            FINISHED.replace(TOOL_CALLS, CHAT_FUNCTION_CALL),
            DONE_EVENT,
        )
        val answer = rig.chat(key, STREAMED_CHAT, extra = session).body()
        assertTrue(ERROR_TEXT in answer && """"finish_reason":"stop"""" in answer, answer)
        assertFalse(CHAT_FUNCTION_CALL in answer, answer)
    }

    @Test
    fun `unresolved calls cannot exhaust the name buffer or receive a clean ending`() {
        box.events = listOf(delta("""{"index":0,"id":"${"x".repeat(70_000)}"}"""), DONE_EVENT)
        val answer = rig.chat(key, STREAMED_CHAT, extra = session).body()
        assertTrue("tool_policy_disallowed" in answer, answer)
        assertFalse(DONE_EVENT in answer || TOOL_CALLS in answer)
    }

    @Test
    fun `a denied tool discovered at EOF cannot receive the usage editor's synthetic DONE`() {
        box.events = listOf(delta("""{"index":0,"custom":{"name":"erase"}}"""))
        val answer = rig.chat(key, STREAMED_CHAT, extra = session).body()
        assertTrue("tool_policy_disallowed" in answer, answer)
        assertFalse("erase" in answer || DONE_EVENT in answer, answer)
    }

    @Test
    fun `allowed whole calls keep original bytes and streamed finish reasons are per choice`() {
        binding.mode = DisallowedToolCallMode.RETURN_TOOL_ERROR
        box.response = """{ "choices": [ {"message":{"tool_calls":[{"name":"read"}]}} ] }"""
        assertEquals(box.response, rig.chat(key, REQUEST, extra = session).body())
        val read = """{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"read"}}]}}"""
        val erase = """{"index":1,"delta":{"tool_calls":[{"index":0,"name":"erase","id":"private-id"}]}}"""
        val end = """{"index":0,"delta":{},"finish_reason":"tool_calls"}"""
        box.events = listOf(
            """data: {"choices":[$read,$erase]}""",
            """data: {"choices":[$end,${end.replace("0", "1")}]}""",
            DONE_EVENT,
        )
        val answer = rig.chat(key, STREAMED_CHAT, extra = session).body()
        assertTrue("read" in answer && ERROR_TEXT in answer && "private-id" !in answer, answer)
        assertTrue(end in answer && end.replace("0", "1").replace(TOOL_CALLS, "stop") in answer, answer)
    }

    private val whole = """
        {"choices":[
          {"message":{"content":"keep","tool_calls":[{"function":{"name":"read"}},
            {"custom":{"name":"erase","input":"hidden"}}]},"finish_reason":"tool_calls"},
          {"message":{"function_call":{"name":"erase","arguments":"hidden"}},"finish_reason":"function_call"}
        ]}
    """.trimIndent()

    private val fragments = listOf(
        delta("""{"index":0,"id":"hidden-id","function":{"arguments":""}}"""),
        """data: {"choices":[{"index":1,"delta":{"content":"other choice"}},""" +
            """{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"era"}}]}}]}""",
        delta("""{"index":0,"function":{"name":"se","arguments":"hidden-args"}}"""),
    )

    private fun delta(tool: String): String =
        """data: {"choices":[{"index":0,"delta":{"tool_calls":[$tool]}}]}"""

    private class Binding : ToolSurfacePolicyResolver {
        @Volatile var principal: NativePrincipal? = null

        @Volatile var mode = DisallowedToolCallMode.REFUSE

        override fun resolve(sessionId: String): ActiveToolSurface? = null

        override fun resolveNative(
            sessionId: String,
            launchOwner: String,
            keyId: String,
            person: String,
            command: String,
        ): ActiveToolSurface? {
            if (principal != NativePrincipal(keyId, person, command)) return null
            if (sessionId != "session" || launchOwner != "owner") return null
            val policy = ToolSurfacePolicy(listOf("read"), compactToolResults = true, disallowedCallMode = mode)
            return ActiveToolSurface(policy, "digest")
        }
    }

    private class Evidence : TurnLifecycleObserver {
        @Volatile var applied: ToolSurfaceTurnMetrics? = null

        @Volatile var sent: ToolSurfaceTurnMetrics? = null

        val denied = CopyOnWriteArrayList<DisallowedToolCallMode>()

        override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
            applied = metrics
        }

        override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
            denied.add(mode)
        }

        override fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long) {
            sent = applied
        }

        override fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?) = Unit
    }
}
