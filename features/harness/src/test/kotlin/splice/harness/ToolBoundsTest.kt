// A tool splice answers is bounded (docs/specs/harness.md, decision 14): one call has a time limit, one result a
// largest size, and a request's rounds a cap where somebody set one. Each test drives turns through a head whose
// provider answers with the model's calls, and reads what the provider was sent back and what the client's stream
// carried. No limit ends the turn: the model is told in the call's result and answers.
//
// What a turn has spent bounds it too (decision 15): asked between its rounds, the listener that relayed it can end
// it, and then it ends as an answer that says why. And a count of a request counts the tool the head adds to it.
package splice.harness

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.budget.HeadBudget
import splice.core.budget.NoHeadBudget
import splice.core.capability.ToolLimits
import splice.core.server.ServedSpend
import splice.core.server.ServedTokens
import splice.core.server.ServedTurnBoard
import splice.core.server.SpentLimit
import splice.core.server.TurnLimit
import splice.core.turn.SERVED_TURN_HEADER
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
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ToolBoundsTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)

    /** Let go when the test ends, so a handler that blocks does not outlive it. */
    private val letGo = CompletableFuture<Unit>()

    @AfterEach
    fun close() {
        letGo.complete(Unit)
        rig.close()
    }

    /** A mode's tool with [limits], answered by [work]. */
    private class Tool(private val limits: ToolLimits, private val work: suspend () -> String) : AgentToolPort {
        override suspend fun offer(session: AgentSession): AgentOffer =
            AgentOffer(listOf(AgentOfferedTool(TOOL, "Local", SCHEMA, "notes: look_up", limits = limits)))

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer =
            AgentToolAnswer(work(), error = false)
    }

    private fun head(limits: ToolLimits, work: suspend () -> String) =
        rig.head(emptyList(), workers = RigWorkers(tools = Tool(limits, work)))

    /** A head with the tool, whose turns a listener relays and hears of on [board]. */
    private fun relayed(board: ServedTurnBoard) =
        rig.head(emptyList(), workers = RigWorkers(tools = Tool(ToolLimits()) { "found it" }, served = board))

    /** The model calls the tool once, then answers when the request carries a result. */
    private fun callsOnce() {
        rig.messages = { body -> if (RESULT in body) stream(said(ANSWER)) else stream(said(ASKING), call(1)) }
    }

    /** The model calls the tool on every request, until a result tells it the turn's rounds reached their cap when
     *  [heeds], and whatever it is told when not. */
    private fun callsForever(heeds: Boolean) {
        rig.messages = { body ->
            if (heeds && "max_rounds" in body) stream(said(ANSWER)) else stream(said(ASKING), call(rig.provider.size))
        }
    }

    /** The tool results the provider's request number [at] (from 0) carries in its last message. */
    private fun results(at: Int): List<JsonObject> {
        val messages = Json.parseToJsonElement(rig.provider[at]).jsonObject.getValue("messages").jsonArray
        return messages.last().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.text(): String = getValue("content").jsonPrimitive.content

    @Test
    fun `a turn its listener ends between two rounds ends as an answer that says why, its last calls not run`() =
        runBlocking {
            val board = ServedTurnBoard()
            val head = relayed(board)
            callsForever(heeds = false)
            // The listener lets the turn go on after its first round and ends it after its second.
            val heard = CopyOnWriteArrayList<ServedSpend>()
            val ended = board.expect(RELAYED) { soFar ->
                SpentLimit(TurnLimit.TEAM_BUDGET, SPENT).takeIf { heard.apply { add(soFar) }.size > 1 }
            }

            val stream = rig.send(head, Turn("s1", opening("Look it up")), mapOf(SERVED_TURN_HEADER to RELAYED))

            val note = "[splice: this turn ended here and the model's last tool calls were not run: $SPENT.]"
            assertTrue(note in stream, stream)
            assertTrue("\"stop_reason\":\"end_turn\"" in stream, stream)
            assertFalse(TOOL in stream, stream)
            assertEquals(1, Regex("event: message_stop").findAll(stream).count(), stream)
            // The first round's call was worked and the model read its result; the second round's never ran.
            assertEquals("found it", results(1).single().text())
            assertEquals(2, rig.provider.size, "the provider is not asked again once the turn has run out")

            // The listener heard one round's bill, then two, and the turn's word to it says what it was.
            val turn = ended.get(ENDED_S, TimeUnit.SECONDS)
            assertEquals(listOf(ONE_ROUND, TWO_ROUNDS), heard.map { it.tokens })
            assertEquals(TWO_ROUNDS, turn.tokens)
            assertEquals(listOf(2L, 1L), listOf(turn.loop.rounds, turn.loop.toolCalls))
            assertEquals(TurnLimit.TEAM_BUDGET, turn.loop.endedBy)
        }

    @Test
    fun `a turn the provider's own daily budget ends says so to the listener that let it go on`() = runBlocking {
        val board = ServedTurnBoard()
        val budget = object : HeadBudget by NoHeadBudget {
            override fun endsAfter(account: String?, model: String, counters: Map<String, Long>): String = SPENT
        }
        val tool = Tool(ToolLimits()) { "found it" }
        val head = rig.head(emptyList(), workers = RigWorkers(tools = tool, served = board, budget = budget))
        callsForever(heeds = false)
        val ended = board.expect(RELAYED) { null }

        val stream = rig.send(head, Turn("s1", opening("Look it up")), mapOf(SERVED_TURN_HEADER to RELAYED))

        assertTrue(SPENT in stream, stream)
        assertEquals(1, rig.provider.size, "the provider is not asked again")
        assertEquals(TurnLimit.PROVIDER_BUDGET, ended.get(ENDED_S, TimeUnit.SECONDS).loop.endedBy)
    }

    @Test
    fun `a turn that answers every call says its rounds and its calls, and a turn with none says one round`() =
        runBlocking {
            val board = ServedTurnBoard()
            val head = relayed(board)
            callsOnce()
            val looped = board.expect(RELAYED)
            rig.send(head, Turn("s1", opening("Look it up")), mapOf(SERVED_TURN_HEADER to RELAYED))
            rig.messages = { stream(said(ANSWER)) }
            val plain = board.expect(PLAIN)
            rig.send(head, Turn("s2", opening("Say it")), mapOf(SERVED_TURN_HEADER to PLAIN))

            val first = looped.get(ENDED_S, TimeUnit.SECONDS)
            assertEquals(listOf(2L, 1L), listOf(first.loop.rounds, first.loop.toolCalls))
            assertNull(first.loop.endedBy, "no limit ended it")
            assertEquals(TWO_ROUNDS, first.tokens)
            val second = plain.get(ENDED_S, TimeUnit.SECONDS)
            assertEquals(listOf(1L, 0L, 0L), listOf(second.loop.rounds, second.loop.toolCalls, second.loop.toolMs))
            assertEquals(ONE_ROUND, second.tokens)
        }

    @Test
    fun `a count of a request counts the tool the head adds to it`() = runBlocking {
        val adding = head(ToolLimits()) { "found it" }
        val plain = rig.head(emptyList())
        val turn = Turn("s1", opening("Look it up"))

        val more = rig.counted(adding, turn) - rig.counted(plain, turn)

        // The tool as the provider is sent it, and the comma that joins it to the client's own, at three bytes a token.
        rig.send(adding, turn)
        val sent = Json.parseToJsonElement(rig.provider.last()).jsonObject.getValue("tools").jsonArray
        val offered = sent.single { it.jsonObject.getValue("name").jsonPrimitive.content == TOOL }
        val tokens = (offered.toString().toByteArray().size + 1) / BYTES_A_TOKEN
        assertTrue(more in tokens - 1..tokens + 1, "the count grew by $more for a tool of about $tokens tokens")
    }

    private fun JsonObject.failed(): Boolean = get("is_error")?.jsonPrimitive?.booleanOrNull == true

    @Test
    fun `a tool that never answers is given up at its time limit, and the model is told and answers`() = runBlocking {
        val head = head(ToolLimits(timeoutS = 1)) { awaitCancellation() }
        callsOnce()

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertTrue(ANSWER in stream && "\"stop_reason\":\"end_turn\"" in stream, stream)
        val told = results(1).single()
        assertTrue(told.failed(), told.toString())
        assertEquals(
            "notes: look_up did not answer within its time limit of 1 s, so splice stopped waiting for it. " +
                "The call may still have taken effect: check before calling it again.",
            told.text(),
        )
    }

    @Test
    fun `a tool that blocks past its time limit does not hold the turn`() = runBlocking {
        val head = head(ToolLimits(timeoutS = 1)) {
            letGo.get(BLOCKED_S, TimeUnit.SECONDS)
            "too late"
        }
        callsOnce()

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertTrue(ANSWER in stream, stream)
        assertTrue("its time limit of 1 s" in results(1).single().text(), rig.provider[1])
        assertFalse("too late" in rig.provider[1], rig.provider[1])
    }

    @Test
    fun `a result over its tool's size is cut where a character ends and says so, within the size`() = runBlocking {
        val head = head(ToolLimits(maxResultBytes = SMALL)) { "é".repeat(LONG) }
        callsOnce()

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertTrue(ANSWER in stream, stream)
        val told = results(1).single()
        assertFalse(told.failed(), "a cut result is still the tool's result")
        val text = told.text()
        assertTrue(text.toByteArray().size <= SMALL, "${text.toByteArray().size} bytes")
        assertTrue(text.startsWith("ééé") && '\uFFFD' !in text, text.take(CONTEXT))
        val notice = "[splice cut this result here: notes: look_up returned ${LONG * 2} bytes and its limit is " +
            "$SMALL (max_result_bytes). Ask for less at a time to read the rest.]"
        assertTrue(text.endsWith(notice), text.takeLast(CONTEXT))
    }

    @Test
    fun `a result within its tool's size goes to the model whole`() = runBlocking {
        val whole = "é".repeat(SMALL / 2)
        val head = head(ToolLimits(maxResultBytes = SMALL)) { whole }
        callsOnce()

        rig.send(head, Turn("s1", opening("Look it up")))

        assertEquals(whole, results(1).single().text())
    }

    @Test
    fun `nothing caps a turn's rounds unless a cap is set`() = runBlocking {
        val head = head(ToolLimits()) { "found it" }
        rig.messages = { body ->
            if (rig.provider.size > MANY) stream(said(ANSWER)) else stream(said(ASKING), call(rig.provider.size))
        }

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertTrue(ANSWER in stream, stream)
        assertEquals(List(MANY) { "found it" }, (1..MANY).map { results(it).single().text() })
    }

    @Test
    fun `at a set cap the model's calls are not run, it is told so, and it answers`() = runBlocking {
        val head = head(ToolLimits(maxRounds = 2)) { "found it" }
        callsForever(heeds = true)

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertTrue(ANSWER in stream && "\"stop_reason\":\"end_turn\"" in stream, stream)
        assertFalse(TOOL in stream, stream)
        assertEquals(1, Regex("event: message_stop").findAll(stream).count(), stream)
        assertEquals(listOf("found it", "found it"), listOf(results(1), results(2)).map { it.single().text() })
        val told = results(CAPPED).single()
        assertTrue(told.failed(), told.toString())
        assertEquals(
            "notes: look_up was not run: this turn reached its limit of 2 rounds of tool calls (max_rounds). " +
                "Call no more tools in this turn. Answer now with what you have, and say what is left to do.",
            told.text(),
        )
        assertEquals(CAPPED + 1, rig.provider.size, "the model answered the request that told it")
    }

    @Test
    fun `a model that calls again after it is told ends the turn as an answer that says why`() = runBlocking {
        val head = head(ToolLimits(maxRounds = 2)) { "found it" }
        callsForever(heeds = false)

        val stream = rig.send(head, Turn("s1", opening("Look it up")))

        assertEquals(CAPPED + 1, rig.provider.size, "the provider is asked once after the model is told, and no more")
        assertFalse(TOOL in stream, stream)
        assertTrue("\"stop_reason\":\"end_turn\"" in stream, stream)
        assertEquals(1, Regex("event: message_stop").findAll(stream).count(), stream)
        val note = "[splice: this turn reached its limit of 2 rounds of tool calls (max_rounds), and the model's " +
            "last calls were not run. Ask it to continue, or raise max_rounds.]"
        assertTrue(note in stream, stream)

        // The session goes on: the client's copy of that answer is put back as what the provider produced.
        rig.messages = { stream(said(ANSWER)) }
        val shown = List(CAPPED + 1) { ASKING } + note
        val copy = shown.joinToString(",") { """{"type":"text","text":${JsonPrimitive(it)}}""" }
        val history = opening("Look it up").dropLast(1) +
            """,{"role":"assistant","content":[$copy]},{"role":"user","content":[{"type":"text","text":"go on"}]}]"""
        val next = rig.send(head, Turn("s1", history))

        assertTrue(ANSWER in next, next)
        val sent = rig.provider.last()
        assertTrue((1..CAPPED).all { "\"tool_use_id\":\"${id(it)}\"" in sent }, sent)
        assertFalse(id(CAPPED + 1) in sent, "the call that was never answered is left out: $sent")
    }

    // Jan 1, 2027: the rounds were counted from nothing each time a mode's on_stop hook continued the turn, so one
    // request worked the cap again after every continue.
    @Test
    fun `a turn its mode's on_stop hook continues has the request's cap, and its calls past it are not run`() =
        capHoldsAcrossAContinue()

    @Test
    fun `the cap holds across a continue where the model writes text beside its calls`() =
        capHoldsAcrossAContinue(said(ASKING))

    /** The model calls the tool, with [beside] before the call, until the results it was just sent tell it the cap was
     *  reached. A continue carries the results before it, so only the last message says what it was just told. */
    private fun capHoldsAcrossAContinue(vararg beside: Block) =
        runBlocking {
            var stops = 0
            val once = HookRun { if (stops++ == 0) HookAnswer.Continue("Please verify.") else HookAnswer.Pass }
            val hooks = ModeHookPort { _ ->
                listOf(HookSpec("demo", HookMoment.ON_STOP, 0, HOOK_MS, false, HookWorker.InProcess(once)))
            }
            val tool = Tool(ToolLimits(maxRounds = 2)) { "found it" }
            val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks, tools = tool))
            rig.messages = {
                val told = results(rig.provider.lastIndex).any { "max_rounds" in it.toString() }
                if (told) stream(said(ANSWER)) else stream(*beside, call(rig.provider.size))
            }

            val stream = rig.send(head, Turn("s1", opening("Look it up")))

            // Two rounds are worked, the third is not and the model answers; the hook continues the turn, and the
            // model's next call is past the same cap.
            val continued = CAPPED + 1
            assertTrue("Please verify." in rig.provider[continued], rig.provider[continued])
            val told = results(continued + 1).single()
            assertTrue(told.failed(), told.toString())
            assertTrue("reached its limit of 2 rounds of tool calls (max_rounds)" in told.text(), told.text())
            assertEquals(continued + 2, rig.provider.size, "the model answered the request that told it")
            assertTrue(ANSWER in stream && "\"stop_reason\":\"end_turn\"" in stream, stream)
            assertFalse(TOOL in stream, stream)
        }
}

private const val TOOL = "mcp__notes__look_up"
private const val RELAYED = "relayed-turn"
private const val PLAIN = "relayed-plain-turn"
private const val SPENT = "the daily budget of ada is spent: 1.2 of 1 USD"
private const val ENDED_S = 30L
private const val BYTES_A_TOKEN = 3

/** What the scripted provider bills a round (stream): 3 of prompt and 2 of answer. */
private val ONE_ROUND = ServedTokens(prompt = 3, cached = 0, completion = 2)
private val TWO_ROUNDS = ServedTokens(prompt = 6, cached = 0, completion = 4)
private const val ASKING = "Looking it up."
private const val ANSWER = "Here is what I found."
private const val RESULT = "\"tool_result\""

/** The request that carries the results of the round past a cap of two: the third the provider is sent, from 0. */
private const val CAPPED = 3
private const val MANY = 12
private const val SMALL = 2048
private const val LONG = 3000
private const val CONTEXT = 300
private const val BLOCKED_S = 20L
private const val HOOK_MS = 5_000L

private val SCHEMA = buildJsonObject { put("type", "object") }

private fun id(round: Int): String = "toolu_01lookup$round"

/** One block of the model's message: how it starts, and the delta that fills it. */
private data class Block(val start: String, val delta: String)

private fun said(text: String) = Block("""{"type":"text","text":""}""", """{"type":"text_delta","text":"$text"}""")

private fun call(round: Int) = Block(
    """{"type":"tool_use","id":"${id(round)}","name":"$TOOL","input":{}}""",
    """{"type":"input_json_delta","partial_json":"{}"}""",
)

/** A Messages stream of [blocks], which stops for a tool when one of them calls one. */
private fun stream(vararg blocks: Block): String {
    val stop = if (blocks.any { "tool_use" in it.start }) "tool_use" else "end_turn"
    val events = mutableListOf("message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""")
    blocks.forEachIndexed { at, b ->
        events += "content_block_start" to """{"type":"content_block_start","index":$at,"content_block":${b.start}}"""
        events += "content_block_delta" to """{"type":"content_block_delta","index":$at,"delta":${b.delta}}"""
        events += "content_block_stop" to """{"type":"content_block_stop","index":$at}"""
    }
    events += "message_delta" to
        """{"type":"message_delta","delta":{"stop_reason":"$stop"},"usage":{"output_tokens":2}}"""
    events += "message_stop" to """{"type":"message_stop"}"""
    return events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
}
