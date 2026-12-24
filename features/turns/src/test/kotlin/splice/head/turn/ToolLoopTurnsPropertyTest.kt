// Goal (fix 4 of the Oct 27 Responses fixes): the turn-state token the backend returns is echoed on every later
// request of the same Claude Code turn, from the person's prompt through each tool-result request to the final answer,
// and a new prompt starts without one. Codex keeps one token per turn, the first the backend returned (codex-rs
// core/src/client.rs: ModelClientSession's turn_state OnceLock), and never carries it into the next turn.
//
// The property, over generated sessions: several conversations (a main thread and its subagents, in one session or
// several) interleave prompts and tool results in any order, and the backend answers some requests with a token and
// some with none. Every request echoes exactly the first token its own Claude Code turn received before it, and nothing
// when its turn has received none yet. The model is the rule itself, kept per conversation.
//
// A prompt is the person's words, wherever Claude Code puts them. It sends the text a person types while a tool runs in
// the same user message as that tool's result (claudex's trace, 29 distinct user messages
// carried a tool result and then a text block, 10 of them with one result and text of 20 characters or less), and it
// files its own notes for the model as text blocks too, which are never a message (ClientNotes). So text beside a tool
// result opens a turn and a note beside one does not. A skill's instructions stand beside a result as well, and nothing
// marks them (Claude Code 2.1.357, Dec 23): beside a skill's result, only text with one of the client's lines about the
// person opens a turn. A subagent is told apart by the agent id Claude Code heads its
// requests with (the same trace, on every request of all 13 subagents, on no main thread's), because two subagents of
// one session whose first messages are identical share a conversation key by design (TurnScope.conversationKey).
//
// The client writes one message in two ways (2.1.357, Dec 23). While it is a request's newest, its last block carries
// the mark that ends the cached part. From the next request on the mark is gone, and a lone text is a bare string. It
// is still the same prompt, but until that day its turn lost its token over it: 222 of the 1,776 turns of more than one
// request that the codex head traced on Dec 21 to 23.
package splice.head.turn

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import kotlin.random.Random

private const val STATE_HEADER = "x-codex-turn-state"
private const val RUNS = 300
private const val STEPS = 60

/** More conversations than the 1,024 open turns the first cut of this rule kept, so a turn left open while they join
 *  would be the one dropped. */
private const val CROWD = 1_200

/** What Claude Code puts on the last block of a request's newest message. */
private val CACHE_MARK = "cache_control" to buildJsonObject { put("type", "ephemeral") }

/** The tool that loads a skill. */
private const val SKILL = "Skill"

/** What Claude Code writes beside that tool's result: the skill's own words, a command's too. */
private const val SKILL_TEXT = "Base directory for this skill: /synthetic/drill\n\nRead the note twice.\n"
private const val COMMAND_TEXT = "Say the mark.\n"
private val SKILL_TEXTS = listOf(listOf(SKILL_TEXT), listOf(COMMAND_TEXT), listOf(SKILL_TEXT, COMMAND_TEXT))

/** How the person's words arrive there: typed while tools run, which can fall between two skills' texts, or typed after
 *  a stop. */
private const val TYPED_MEANWHILE = "The user sent a new message while you were working:\nread it once\n"
private val TYPED_BESIDE_SKILLS = listOf(
    listOf(SKILL_TEXT, TYPED_MEANWHILE, COMMAND_TEXT),
    listOf(SKILL_TEXT, "[Request interrupted by user for tool use]\n", "read it once"),
)

/** What Claude Code writes beside a tool's result: a reminder, the line after a result that loaded a tool, or both. */
private val CLIENT_NOTES = listOf(
    listOf("<system-reminder>a note the client adds for the model</system-reminder>"),
    listOf("Tool loaded."),
    listOf("Tool loaded.\n", "<system-reminder>a tool the session already has</system-reminder>"),
)

class ToolLoopTurnsPropertyTest {

    /** One conversation as Claude Code holds it: its messages so far, and the token its current turn holds. [agent] is
     *  the agent id its requests carry, null for a main thread. */
    private class Conversation(val session: String, val key: String, val agent: String? = null) {
        private val messages = mutableListOf<Pair<String, List<JsonObject>>>()
        var turnToken: String? = null
        private var calls = 0
        private var beforePrompt = 0
        private val started: Boolean get() = messages.isNotEmpty()

        /** The person's next message, with [file] when they attach one. */
        fun prompt(words: String, file: JsonObject? = null) {
            beforePrompt = messages.size
            if (started) messages += "assistant" to listOf(text("done"))
            messages += "user" to listOfNotNull(text(words), file)
            turnToken = null
        }

        /** The person goes back to where they typed the last [prompt], as Claude Code's rewind does. */
        fun rewind() {
            messages.subList(beforePrompt, messages.size).clear()
        }

        /** A result of [tool] with [beside] it what the client wrote for the model there, which is not a prompt. */
        fun toolResult(beside: List<String> = emptyList(), tool: String = "Read") {
            calls += 1
            val id = "toolu_${key}_$calls"
            val call = buildJsonObject {
                put("type", "tool_use")
                put("id", id)
                put("name", tool)
                putJsonObject("input") {}
            }
            val result = buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", id)
                put("content", "ok $calls")
            }
            messages += "assistant" to listOf(call)
            messages += "user" to listOf(result) + beside.map(::text)
        }

        /** The person typed what [beside] holds of theirs: Claude Code sends it in the message of [tool]'s result. */
        fun promptAfterToolResult(beside: List<String>, tool: String = "Read") {
            toolResult(beside, tool)
            turnToken = null
        }

        /** One more message, picked at random. A tool result continues the turn, and so does one the client files a
         *  note or a skill's text beside. A prompt, the first message, and text the person types while a tool runs each
         *  start one. The same words may open two turns, as a person can type a thing twice. */
        fun goOn(random: Random) = when {
            !started || random.nextInt(3) == 0 -> prompt("prompt ${random.nextInt(3)}")
            random.nextInt(4) == 0 -> promptAfterToolResult(listOf("prompt ${random.nextInt(3)}"))
            random.nextInt(4) == 0 -> toolResult(CLIENT_NOTES.random(random))
            random.nextInt(4) == 0 -> toolResult(SKILL_TEXTS.random(random), SKILL)
            random.nextInt(4) == 0 -> promptAfterToolResult(TYPED_BESIDE_SKILLS.random(random), SKILL)
            else -> toolResult()
        }

        /** The messages of the next request as Claude Code writes them: the newest with the cache mark on its last
         *  block, and in any other a lone text as a bare string. */
        fun written(): JsonArray = JsonArray(
            messages.mapIndexed { at, (role, blocks) ->
                val content = if (at == messages.lastIndex) {
                    JsonArray(blocks.dropLast(1) + JsonObject(blocks.last() + CACHE_MARK))
                } else {
                    blocks.singleOrNull()?.get("text") ?: JsonArray(blocks)
                }
                buildJsonObject {
                    put("role", role)
                    put("content", content)
                }
            },
        )

        private fun text(words: String): JsonObject = buildJsonObject {
            put("type", "text")
            put("text", words)
        }
    }

    private fun file(kind: String, data: String): JsonObject = buildJsonObject {
        put("type", kind)
        putJsonObject("source") {
            put("type", "base64")
            put("data", data)
        }
    }

    private fun meta(conversation: Conversation) = TurnMeta(
        compact = false,
        route = TurnRoute(
            stream = true,
            originalModel = "claude-codex--m",
            upstreamModel = "m",
            clientMaxTokens = null,
        ),
        reasoning = TurnReasoning(ReasoningDisplay.TEXT, "high", null, null),
        scope = TurnScope(conversationKey = conversation.key, sessionId = conversation.session),
    )

    /** One request of [conversation] as it stands, joined to the turn it continues. */
    private fun send(turns: ToolLoopTurns, conversation: Conversation): TurnMeta {
        val body = """{"model":"m","stream":true,"messages":${conversation.written()}}"""
        val meta = meta(conversation)
        turns.join(meta, AnthropicParse.parseAnthropicBody(body), conversation.agent)
        return meta
    }

    /** What the request [send] sent carries upstream: the token of the turn it joined, or null. */
    private fun echoed(meta: TurnMeta): String? = meta.upstreamHeaders.snapshot()[STATE_HEADER]

    /** [conversation]'s next request, which the backend answers with [token]. Returns what the request echoed. */
    private fun sendAnswered(turns: ToolLoopTurns, conversation: Conversation, token: String): String? {
        val meta = send(turns, conversation)
        val carried = echoed(meta)
        meta.upstreamHeaders.capture(STATE_HEADER, token)
        if (conversation.turnToken == null) conversation.turnToken = token
        return carried
    }

    @Test
    fun `every request echoes the first token its own Claude Code turn received, and a new prompt starts empty`() {
        repeat(RUNS) { run ->
            val random = Random(run)
            val turns = ToolLoopTurns()
            val sessions = List(1 + random.nextInt(2)) { "session-$run-$it" }
            // Subagents of one session can open with identical words, so conversations share keys here: the agent id
            // a request carries is what tells them apart, and only the first conversation is a main thread.
            val conversations = List(1 + random.nextInt(4)) {
                val agent = if (it == 0) null else "agent-$run-$it"
                Conversation(sessions.random(random), "conv-$run-${random.nextInt(2)}", agent)
            }
            var issued = 0
            repeat(STEPS) { step ->
                val conversation = conversations.random(random)
                conversation.goOn(random)
                val meta = send(turns, conversation)

                assertEquals(
                    conversation.turnToken,
                    echoed(meta),
                    "run $run step $step: the request carries its own turn's first token",
                )
                if (random.nextInt(4) != 0) {
                    issued += 1
                    val token = "token-$run-$issued"
                    meta.upstreamHeaders.capture(STATE_HEADER, token)
                    if (conversation.turnToken == null) conversation.turnToken = token
                }
            }
        }
    }

    @Test
    fun `text the person types beside a tool result starts a turn, and the client's notes beside one do not`() {
        val turns = ToolLoopTurns()
        val conversation = Conversation("session-interrupted", "conv-interrupted")

        conversation.prompt("run the probe on both files")
        assertNull(sendAnswered(turns, conversation, "token-first-turn"), "the prompt opens a turn with no token")
        conversation.toolResult()
        assertEquals("token-first-turn", echoed(send(turns, conversation)), "the tool result continues that turn")
        for (notes in CLIENT_NOTES) {
            conversation.toolResult(notes)
            assertEquals("token-first-turn", echoed(send(turns, conversation)), "nobody typed $notes")
        }

        // The person types while the second tool runs: Claude Code sends the words in that tool's result message.
        val typed = "<system-reminder>a note</system-reminder> stop and summarize instead"
        conversation.promptAfterToolResult(listOf(typed))
        assertNull(sendAnswered(turns, conversation, "token-second-turn"), "the new prompt starts without a token")
        conversation.toolResult()
        assertEquals(
            "token-second-turn",
            echoed(send(turns, conversation)),
            "the next result carries the new turn's token",
        )
    }

    @Test
    fun `a skill's text beside its result continues the turn, and what the person types there starts one`() {
        val turns = ToolLoopTurns()
        val conversation = Conversation("session-skills", "conv-skills")

        conversation.prompt("run the drill")
        assertNull(sendAnswered(turns, conversation, "token-run"), "the prompt opens a turn with no token")
        for (texts in SKILL_TEXTS) {
            conversation.toolResult(texts, SKILL)
            assertEquals("token-run", echoed(send(turns, conversation)), "nobody typed $texts")
        }
        for (texts in TYPED_BESIDE_SKILLS) {
            conversation.promptAfterToolResult(texts, SKILL)
            assertNull(sendAnswered(turns, conversation, "token-typed"), "the person typed part of $texts")
            conversation.toolResult()
            assertEquals("token-typed", echoed(send(turns, conversation)), "the next result continues the new turn")
        }
    }

    @Test
    fun `a turn whose prompt has a file keeps its token, and the same words with another file start a turn`() {
        for (kind in listOf("image", "document")) {
            val turns = ToolLoopTurns()
            val conversation = Conversation("session-files", "conv-files")

            conversation.prompt("what is wrong here", file(kind, "Zmlyc3Q="))
            assertNull(sendAnswered(turns, conversation, "token-first-file"), "the prompt opens a turn with no token")
            conversation.toolResult()
            assertEquals("token-first-file", echoed(send(turns, conversation)), "the result continues the $kind's turn")

            conversation.rewind()
            conversation.prompt("what is wrong here", file(kind, "c2Vjb25k"))
            assertNull(echoed(send(turns, conversation)), "asked again with another $kind, it starts a turn")
        }
    }

    @Test
    fun `two subagents of one session whose first messages are identical each keep their own turn`() {
        val turns = ToolLoopTurns()
        val opening = "summarize the synthetic side task"
        val first = Conversation("session-subagents", "conv-identical", agent = "agent-first")
        val second = Conversation("session-subagents", "conv-identical", agent = "agent-second")

        first.prompt(opening)
        assertNull(sendAnswered(turns, first, "token-first-subagent"), "the first subagent's prompt starts bare")
        second.prompt(opening)
        assertNull(sendAnswered(turns, second, "token-second-subagent"), "the second subagent's prompt starts bare")

        first.toolResult()
        assertEquals("token-first-subagent", echoed(send(turns, first)), "the first subagent keeps its own token")
        second.toolResult()
        assertEquals("token-second-subagent", echoed(send(turns, second)), "the second subagent keeps its own token")
    }

    @Test
    fun `a turn left open while a crowd of other conversations joins still echoes its token`() {
        val turns = ToolLoopTurns()
        val waiting = Conversation("session-waiting", "conv-waiting")

        waiting.prompt("run the long probe")
        assertNull(sendAnswered(turns, waiting, "token-waiting-turn"), "the prompt opens the turn")

        repeat(CROWD) { n ->
            val other = Conversation("session-crowd-$n", "conv-crowd-$n")
            other.prompt("another person's prompt $n")
            sendAnswered(turns, other, "token-crowd-$n")
        }

        waiting.toolResult()
        assertEquals(
            "token-waiting-turn",
            echoed(send(turns, waiting)),
            "the waiting turn still carries its own token",
        )
    }
}
