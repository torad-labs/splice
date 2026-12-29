// What a finished Responses round leaves behind it, through the real HeadServer and a real HTTP upstream: the usage
// row says which counts the backend measured, an empty answer's log line names what was streamed, and every tool search
// the round asked for is answered.
package splice.head

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesToolQuirks
import splice.dialect.responses.tools.ToolDeferralPolicy
import java.nio.file.Path

private const val EMPTY_LINE = "[gateway] empty-turn shape"
private const val DEFERRED_TOOL = "mcp__calendar__list"

class HeadServerResponsesRoundTest(@param:TempDir private val tmp: Path) {

    @Test
    fun `the usage row marks each count the backend measured, a zero cache read included`() {
        val usage = """{"input_tokens":4,"output_tokens":1,"input_tokens_details":{"cached_tokens":0}}"""
        ResponsesStreamHead(tmp, plain) { upstream, _ ->
            upstream.say("done")
            upstream.event(completed(""","usage":$usage"""))
        }.use { head ->
            val reply = runBlocking { head.turn() }
            assertTrue("message_stop" in reply, reply)

            val row = Json.parseToJsonElement(checkNotNull(head.perfRow()) { "the turn wrote no row" }).jsonObject
            val measured = row.filter { (key, value) ->
                key.startsWith("usage_observed_") && value.jsonPrimitive.content == "1"
            }
            assertEquals(
                setOf("usage_observed_input", "usage_observed_output", "usage_observed_cache_read"),
                measured.keys,
                "$row",
            )
        }
    }

    @Test
    fun `an empty answer whose completion lists no output names the items it streamed`() {
        ResponsesStreamHead(tmp, plain) { upstream, _ ->
            val reasoning = """{"type":"reasoning","id":"rs_1"}"""
            upstream.event(added(reasoning))
            upstream.event(done(reasoning))
            upstream.event(completed())
        }.use { head ->
            runBlocking { head.turn() }
            val line = head.logs.last { EMPTY_LINE in it }
            assertTrue("status=completed items=<none> streamed=[reasoning(summary=0,enc=0)]" in line, line)
        }
    }

    @Test
    fun `an empty answer that streamed items without end is named in one short line`() {
        val type = "unknown_" + "x".repeat(1_000)
        ResponsesStreamHead(tmp, plain) { upstream, _ ->
            repeat(500) { upstream.event(added("""{"type":"$type"}""")) }
            upstream.event(completed(""","output":[]"""))
        }.use { head ->
            runBlocking { head.turn() }
            val line = head.logs.last { EMPTY_LINE in it }
            assertTrue("streamed=[unknown_xxx" in line, line.take(400))
            assertTrue(line.length < 20_000, "the line is ${line.length} characters")
        }
    }

    @Test
    fun `a search only the completion names is answered beside the one that was streamed`() {
        val lite = ResponsesQuirks(
            providerTag = "searching",
            lite = ResponsesLiteQuirks(responsesLiteModelRegex = Regex("gpt-5\\.6")),
            tools = ResponsesToolQuirks(toolSurface = ToolDeferralPolicy(minDeferred = 1)),
        )
        ResponsesStreamHead(tmp, lite) { upstream, before ->
            if (before == 0) {
                val searches = listOf(search("find_a"), search("find_b"))
                upstream.event(added(searches.first()))
                upstream.event(done(searches.first()))
                upstream.event(completed(""","output":$searches"""))
            } else {
                upstream.say("found")
                upstream.event(completed())
            }
        }.use { head ->
            val tools = listOf("Read", DEFERRED_TOOL).map { """{"name":"$it","input_schema":{"type":"object"}}""" }
            val reply = runBlocking { head.turn(tools = "$tools") }
            assertTrue("found" in reply, reply)

            val answered = head.received.last().getValue("input").jsonArray.map { it.jsonObject }
                .filter { it["type"]?.jsonPrimitive?.content == "tool_search_output" }
            assertEquals(
                listOf("find_a", "find_b"),
                answered.map { it.getValue("call_id").jsonPrimitive.content },
                "every search the round asked for has its answer, once",
            )
            assertTrue(answered.all { DEFERRED_TOOL in "$it" }, "$answered")
        }
    }

    private val plain = ResponsesQuirks(providerTag = "plain", lite = ResponsesLiteQuirks())

    private fun search(id: String): String =
        """{"type":"tool_search_call","call_id":"$id","execution":"client","arguments":{"query":"calendar"}}"""

    private fun ResponsesEvents.say(text: String) {
        event(added("""{"type":"message","id":"msg_1"}"""))
        event("""{"type":"response.output_text.delta","output_index":0,"item_id":"msg_1","delta":"$text"}""")
        event(done("""{"type":"message","id":"msg_1","content":[{"type":"output_text","text":"$text"}]}"""))
    }

    private fun added(item: String) = """{"type":"response.output_item.added","output_index":0,"item":$item}"""

    private fun done(item: String) = """{"type":"response.output_item.done","output_index":0,"item":$item}"""

    private fun completed(fields: String = "") =
        """{"type":"response.completed","response":{"id":"r1","status":"completed"$fields}}"""
}
