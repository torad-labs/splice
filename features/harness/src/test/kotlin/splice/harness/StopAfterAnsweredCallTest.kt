// A mode's `response` and `on_stop` hooks on a turn where splice answered the model's calls (docs/specs/harness.md,
// decision 12, Hooks around the answered calls). Each test drives a turn through a head whose provider writes text
// beside its call, then answers, and reads what the hooks were told, what the provider was sent after a continue, and
// what the client's stream carried: on a provider that streams Messages, and on one that speaks Chat Completions.
package splice.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedTurnBoard
import splice.core.server.SpentLimit
import splice.core.server.TurnLimit
import splice.core.turn.SERVED_TURN_HEADER
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.OpenAiChatProvider
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.harness.hook.HookAnswer
import splice.harness.hook.HookMoment
import splice.harness.hook.HookRun
import splice.harness.hook.HookSpec
import splice.harness.hook.HookWorker
import splice.harness.hook.ModeHookPort
import splice.head.GatewayHead
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class StopAfterAnsweredCallTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)

    /** What each hook was told, by its moment, oldest first. */
    private val told = CopyOnWriteArrayList<Pair<HookMoment, JsonObject>>()

    @AfterEach
    fun close() = rig.close()

    private object LookUp : AgentToolPort {
        override suspend fun offer(session: AgentSession): AgentOffer =
            AgentOffer(listOf(AgentOfferedTool(LOOK_UP, "Local", buildJsonObject { put("type", "object") }, "notes")))

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer =
            AgentToolAnswer(NOTE_FOUND, error = false)
    }

    /** A mode's hook at [moment], which answers the nth time it is asked with the nth of [answers], then passes. */
    private fun hook(moment: HookMoment, vararg answers: HookAnswer): HookSpec {
        val left = ArrayDeque(answers.toList())
        val run = HookRun { call ->
            told += moment to call.body.jsonObject
            left.removeFirstOrNull() ?: HookAnswer.Pass
        }
        return HookSpec("demo", moment, 0, HOOK_LIMIT_MS, false, HookWorker.InProcess(run))
    }

    private fun workers(hooks: List<HookSpec>, served: ServedTurnBoard = ServedTurnBoard()) =
        RigWorkers(hooks = ModeHookPort { hooks }, tools = LookUp, served = served)

    private fun messagesHead(vararg hooks: HookSpec): GatewayHead =
        rig.head(emptyList(), workers = workers(hooks.toList()))

    private fun chatHead(vararg hooks: HookSpec): GatewayHead =
        rig.head(emptyList(), workers = workers(hooks.toList())) { tuning ->
            OpenAiChatProvider(tuning, ChatQuirks(providerTag = HEAD))
        }

    /** The provider answers its nth request with the nth of [rounds], and every one after them with the last. */
    private fun rounds(vararg rounds: String) {
        rig.messages = { rounds[minOf(rig.provider.size, rounds.size) - 1] }
    }

    private suspend fun ask(head: GatewayHead, headers: Map<String, String> = emptyMap()): String =
        rig.send(head, Turn("s1", opening("Look it up")), headers)

    /** What [moment]'s hook was told the answer's blocks are: each one's text, or the name of the tool it calls. */
    private fun told(moment: HookMoment): List<List<String?>> =
        told.filter { it.first == moment }.map { (_, body) -> body.getValue("content").jsonArray.map(::gist) }

    private fun gist(block: JsonElement): String? = listOf("text", "name", "content")
        .firstNotNullOfOrNull { block.jsonObject[it] }?.jsonPrimitive?.contentOrNull

    /** The messages of the provider's request number [at] (from 0), each as its role and its blocks' gists. */
    private fun sent(at: Int): List<String> =
        Json.parseToJsonElement(rig.provider[at]).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }.map {
            val blocks = (it["content"] as? JsonArray)?.map(::gist)
                ?: listOf(it["content"]?.jsonPrimitive?.contentOrNull)
            val calls = (it["tool_calls"] as? JsonArray).orEmpty()
                .map { call -> call.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
            "${it.getValue("role").jsonPrimitive.content}: ${(blocks + calls).filterNotNull().joinToString(" + ")}"
        }

    /** The client got one whole answer, in which the text of every one of [parts] comes once and in order. */
    private fun assertWhole(stream: String, vararg parts: String) {
        assertEquals(1, Regex("event: message_stop").findAll(stream).count(), stream)
        assertTrue("\"stop_reason\":\"end_turn\"" in stream, stream)
        assertFalse(LOOK_UP in stream, stream)
        val texts = Regex("\"text_delta\",\"text\":\"([^\"]*)\"").findAll(stream).map { it.groupValues[1] }.toList()
        assertEquals(parts.toList(), texts, stream)
    }

    @Test
    fun `the hooks are told every block the client is sent, and no call splice answered`() = runBlocking {
        val head = messagesHead(hook(HookMoment.RESPONSE), hook(HookMoment.ON_STOP))
        rounds(frames(words(LOOKING), calls(1)), frames(words(DONE)))

        val stream = ask(head)

        assertEquals(listOf(listOf(LOOKING, DONE)), told(HookMoment.ON_STOP))
        assertEquals(listOf(listOf(LOOKING, DONE)), told(HookMoment.RESPONSE))
        assertEquals(LOOKING + DONE, told.last().second.getValue("text").jsonPrimitive.content)
        assertWhole(stream, LOOKING, DONE)
    }

    @Test
    fun `the hooks are told the same where the provider speaks Chat Completions`() = runBlocking {
        val head = chatHead(hook(HookMoment.RESPONSE), hook(HookMoment.ON_STOP))
        rounds(chat(LOOKING, call = 1), chat(DONE))

        val stream = ask(head)

        assertEquals(listOf(listOf(LOOKING, DONE)), told(HookMoment.ON_STOP))
        assertEquals(listOf(listOf(LOOKING, DONE)), told(HookMoment.RESPONSE))
        assertWhole(stream, LOOKING, DONE)
    }

    @Test
    fun `a continue carries the calls splice answered and their results, and so does every round after it`() =
        runBlocking {
            val board = ServedTurnBoard()
            val hooks = listOf(hook(HookMoment.ON_STOP, HookAnswer.Continue(VERIFY)))
            val head = rig.head(emptyList(), workers = workers(hooks, board))
            rounds(frames(words(LOOKING), calls(1)), frames(words(DONE)), frames(calls(2)), frames(words(VERIFIED)))
            val ended = board.expect(RELAYED_STOP)

            val stream = ask(head, mapOf(SERVED_TURN_HEADER to RELAYED_STOP))

            assertEquals(CONTINUED, sent(2))
            assertEquals(CONTINUED + listOf("assistant: $LOOK_UP", "user: $NOTE_FOUND"), sent(3))
            assertWhole(stream, VERIFIED)
            val turn = ended.get(WAIT_S, TimeUnit.SECONDS)
            assertEquals(listOf(4L, 2L), listOf(turn.loop.rounds, turn.loop.toolCalls))
        }

    @Test
    fun `a continue carries the same where the provider speaks Chat Completions`() = runBlocking {
        val head = chatHead(hook(HookMoment.ON_STOP, HookAnswer.Continue(VERIFY)))
        rounds(chat(LOOKING, call = 1), chat(DONE), chat(null, call = 2), chat(VERIFIED))

        val stream = ask(head)

        val continued = CONTINUED.map { if (it == "user: $NOTE_FOUND") "tool: $NOTE_FOUND" else it }
        assertEquals(continued, sent(2))
        assertEquals(continued + listOf("assistant: $LOOK_UP", "tool: $NOTE_FOUND"), sent(3))
        assertWhole(stream, VERIFIED)
    }

    @Test
    fun `a second continue carries what came before the first one once`() = runBlocking {
        val again = "And once more."
        val head = messagesHead(hook(HookMoment.ON_STOP, HookAnswer.Continue(VERIFY), HookAnswer.Continue(again)))
        rounds(frames(words(LOOKING), calls(1)), frames(words(DONE)), frames(calls(2)), frames(words(VERIFIED)))

        ask(head)

        val second = listOf("assistant: $LOOK_UP", "user: $NOTE_FOUND", "assistant: $VERIFIED", "user: $again")
        assertEquals(CONTINUED + second, sent(4))
    }

    @Test
    fun `a continue after a response hook's rewrite carries the calls, then the answer it rewrote`() = runBlocking {
        val rewrite = HookAnswer.Rewrite(buildJsonObject { put("text", "Rewritten.") })
        val head = messagesHead(
            hook(HookMoment.RESPONSE, rewrite),
            hook(HookMoment.ON_STOP, HookAnswer.Continue(VERIFY)),
        )
        rounds(frames(words(LOOKING), calls(1)), frames(words(DONE)), frames(words(VERIFIED)))

        ask(head)

        assertEquals(CONTINUED.map { if (it == "assistant: $DONE") "assistant: Rewritten." else it }, sent(2))
    }

    @Test
    fun `a turn splice ends at a limit is not continued by on_stop, whose model did not stop`() = runBlocking {
        val board = ServedTurnBoard()
        val hooks = listOf(hook(HookMoment.RESPONSE), hook(HookMoment.ON_STOP, HookAnswer.Continue(VERIFY)))
        val head = rig.head(emptyList(), workers = workers(hooks, board)) { tuning ->
            OpenAiChatProvider(tuning, ChatQuirks(providerTag = HEAD))
        }
        rounds(chat(LOOKING, call = 1))
        board.expect(RELAYED_STOP) { SpentLimit(TurnLimit.PERSON_BUDGET, "the budget is spent") }

        val stream = ask(head, mapOf(SERVED_TURN_HEADER to RELAYED_STOP))

        assertEquals(1, rig.provider.size, "a turn whose budget is spent asks the provider nothing more")
        assertEquals(emptyList<List<String?>>(), told(HookMoment.ON_STOP))
        val note = "[splice: this turn ended here and the model's last tool calls were not run: the budget is spent.]"
        assertEquals(listOf(listOf(LOOKING, note)), told(HookMoment.RESPONSE))
        assertWhole(stream, LOOKING, note)
    }

    @Test
    fun `a response hook is not told a call splice answers beside the client's own`() = runBlocking {
        val head = messagesHead(hook(HookMoment.RESPONSE), hook(HookMoment.ON_STOP))
        rounds(frames(words(LOOKING), calls(1), calls(2, "Read")))

        val stream = ask(head)

        assertEquals(listOf(listOf(LOOKING, "Read")), told(HookMoment.RESPONSE))
        assertEquals(emptyList<List<String?>>(), told(HookMoment.ON_STOP))
        assertTrue("\"name\":\"Read\"" in stream && LOOK_UP !in stream, stream)
    }
}

private const val LOOK_UP = "mcp__notes__find"
private const val NOTE_FOUND = "found it"
private const val LOOKING = "Looking it up."
private const val DONE = "Here is what I found."
private const val VERIFY = "Please verify."
private const val VERIFIED = "It is right."
private const val RELAYED_STOP = "relayed-stop"
private const val WAIT_S = 30L
private const val HOOK_LIMIT_MS = 5_000L

/** The conversation a continue after one answered call asks the provider to go on from. */
private val CONTINUED = listOf(
    "user: Look it up",
    "assistant: $LOOKING + $LOOK_UP",
    "user: $NOTE_FOUND",
    "assistant: $DONE",
    "user: $VERIFY",
)

/** One block of a Messages stream: its start, and the delta that fills it. */
private fun words(text: String): Pair<String, String> =
    """{"type":"text","text":""}""" to """{"type":"text_delta","text":"$text"}"""

private fun calls(round: Int, tool: String = LOOK_UP): Pair<String, String> =
    """{"type":"tool_use","id":"toolu_01find$round","name":"$tool","input":{}}""" to
        """{"type":"input_json_delta","partial_json":"{}"}"""

/** A Messages stream of [blocks], which stops for a tool when one of them calls one. */
private fun frames(vararg blocks: Pair<String, String>): String {
    val stop = if (blocks.any { "tool_use" in it.first }) "tool_use" else "end_turn"
    val body = blocks.flatMapIndexed { at, (start, delta) ->
        listOf(
            """{"type":"content_block_start","index":$at,"content_block":$start}""",
            """{"type":"content_block_delta","index":$at,"delta":$delta}""",
            """{"type":"content_block_stop","index":$at}""",
        )
    }
    val events = listOf("""{"type":"message_start","message":{"usage":{"input_tokens":3}}}""") + body +
        """{"type":"message_delta","delta":{"stop_reason":"$stop"},"usage":{"output_tokens":2}}""" +
        """{"type":"message_stop"}"""
    return events.joinToString("") { "event: ${it.substringAfter(":\"").substringBefore('"')}\ndata: $it\n\n" }
}

/** A Chat Completions stream that says [text] and, when [call] numbers one, calls the tool. */
private fun chat(text: String?, call: Int? = null): String {
    val fields = listOfNotNull(
        text?.let { """"content":"$it"""" },
        call?.let {
            """"tool_calls":[{"index":0,"id":"call_$it","type":"function",""" +
                """"function":{"name":"$LOOK_UP","arguments":"{}"}}]"""
        },
    )
    val finish = if (call == null) "stop" else "tool_calls"
    return """data: {"choices":[{"index":0,"delta":{${fields.joinToString(",")}},"finish_reason":"$finish"}],""" +
        """"usage":{"prompt_tokens":3,"completion_tokens":2}}""" + "\n\ndata: [DONE]\n\n"
}
