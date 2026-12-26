// Dec 15, 2026: Claude Code re-sends a static reminder as a role=system message after every tool round, and a lite turn
// turned each into its own developer item, 52 copies of "Proactive output style is active…" in one gpt-6.3-astra
// request. The model should read a reminder once where it first appears, a distinct message must still ride where the
// client put it, and the next turn's input must still begin with this turn's so the prompt cache holds.
package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning

private val LITE = ResponsesQuirks(
    providerTag = "claudex",
    lite = ResponsesLiteQuirks(responsesLiteModelRegex = Regex("gpt-6")),
)

private const val STYLE = "Proactive output style is active. Execute autonomously, minimize interruptions."
private const val PEER = "Another Claude session sent a message: the build is green."
private const val NUDGE = "The user hasn't heard from you in a while. Say in a few words what you're doing."

class ResponsesContextRepeatTest {
    @Test
    fun `a reminder repeated after every tool round reaches the model once`() {
        val sent = contextTexts(build(rounds(4)))

        assertEquals(listOf(STYLE), sent, "four identical reminders in a row are one")
    }

    @Test
    fun `a distinct message rides where the client put it, and the reminder after it is still a repeat`() {
        val sent = contextTexts(build(rounds(2) + peer() + rounds(2, from = 2)))

        assertEquals(listOf(STYLE, PEER), sent)
    }

    /** Claude Code interleaves its reminders: the style one, then a nudge, every round (Dec 15, 2026: 41 of them in
     *  one gpt-6.1-terra request under a rule that only dropped a repeat of the message right before). */
    @Test
    fun `two reminders that alternate every round reach the model once each`() {
        val sent = contextTexts(build((0 until 4).flatMap { rounds(1, from = it) + nudge() }))

        assertEquals(listOf(STYLE, NUDGE), sent)
    }

    @Test
    fun `the next turn's input begins with this turn's, so the cached prefix holds`() {
        val builder = ResponsesRequestBuilder(LITE)
        val turn = build(rounds(3), builder)
        val next = build(rounds(4), builder)

        assertEquals(turn, next.take(turn.size), "the new round only adds a tail")
    }

    @Test
    fun `a builder that memoized a reminder still sends it once on the next turn`() {
        val builder = ResponsesRequestBuilder(LITE)
        build(rounds(2), builder)

        assertEquals(listOf(STYLE), contextTexts(build(rounds(5), builder)), "the repeat is judged per request")
    }

    @Test
    fun `a style reminder bundled two or three times is still one reminder even on first appearance`() {
        val pair = "$STYLE\n\n$STYLE"
        val builder = ResponsesRequestBuilder(LITE)
        val first = build(context(pair), builder)
        val next = build(context(pair) + rounds(1) + context("$pair\n\n$STYLE"), builder)

        assertEquals(listOf(STYLE), contextTexts(next))
        assertEquals(first, next.take(first.size))
    }

    @Test
    fun `removing repeated styles keeps peer text and other repeated paragraphs intact`() {
        val detail = "$PEER\n\nline one\n\nline one"
        val changed = "Concise output style is active. Be brief."
        val messages = context(STYLE) + context("$STYLE\n\n$detail\n\n$STYLE") + context("$changed\n\n$changed")

        assertEquals(listOf(STYLE, detail, changed), contextTexts(build(messages)))
    }

    private fun context(text: String): List<String> =
        listOf("""{"role":"system","content":${JsonPrimitive(text)}}""")

    private fun contextTexts(input: List<JsonObject>): List<String> =
        input.filter(ResponsesContextMessage::isContext).map { it.getValue("content").jsonPrimitive.content }

    /** [count] tool rounds, each followed by the reminder, as Claude Code sends them. */
    private fun rounds(count: Int, from: Int = 0): List<String> = (from until from + count).flatMap { n ->
        listOf(
            """{"role":"assistant","content":[""" +
                """{"type":"tool_use","id":"call_$n","name":"Read","input":{"path":"$n.kt"}}]}""",
            """{"role":"user","content":[{"type":"tool_result","tool_use_id":"call_$n","content":"line $n"}]}""",
            """{"role":"system","content":"$STYLE"}""",
        )
    }

    private fun peer(): List<String> = listOf("""{"role":"system","content":"$PEER"}""")

    private fun nudge(): List<String> = listOf("""{"role":"system","content":"$NUDGE"}""")

    private fun build(messages: List<String>, builder: ResponsesRequestBuilder = ResponsesRequestBuilder(LITE)):
        List<JsonObject> {
        val body = """{"model":"claude-codex--gpt-6-sol","stream":true,"max_tokens":1024,"system":"You are Splice.",
            "messages":[{"role":"user","content":"Fix the bug."},${messages.joinToString(",")}]}"""
        val parsed = AnthropicParse.parseAnthropicBody(body)
        val opts = BuildOptions(
            compact = false,
            models = ModelIds(original = "claude-codex--gpt-6-sol", upstream = "gpt-6-sol"),
            reasoning = RequestedReasoning(effort = "high", summary = "detailed", display = ReasoningDisplay.TEXT),
            handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
        )
        return builder.build(parsed.typed, parsed.raw, opts).req["input"]!!.jsonArray.map { it.jsonObject }
    }
}
