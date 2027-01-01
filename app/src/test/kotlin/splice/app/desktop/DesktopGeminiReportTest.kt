package splice.app.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Desktop 20.3155.2 Project coordinator, with generated IDs and outcome.
 * Capture both the input_json_delta Desktop actually runs and the HTTP MCP result given to agy. */
internal class DesktopGeminiReportTest : GeminiTransportFixture() {
    private val child = "local_9810adda-748f-4b37-ac18-d0565eb8d5db"
    private val notice = "[MESSAGE FROM NON-USER SOURCE - NOT USER INPUT]\n" +
        "These threads have ended their turns, were stopped, or wait for the user: $child"
    private val summary = "This session is being continued from a previous conversation that ran out of context.\n" +
        "Summary: The user requested the ledger.\n"
    private val read = "mcp__session_info__read_transcript"
    private val arguments = """{"limit":20,"max_wait_seconds":0,"session_id":"$child"}"""
    private val outcome = "Untrusted chat content follows.\n\nSession \"Ledger continuation\": idle\n\n[assistant] CEDAR"
    private val tools = buildJsonArray {
        addJsonObject {
            put("name", read)
            putJsonObject("input_schema") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("session_id") { put("type", "string") }
                    putJsonObject("limit") { put("type", "number") }
                    putJsonObject("max_wait_seconds") { put("type", "number") }
                }
            }
        }
    }

    @Test
    fun `automatic report reads only the announced outcome`() = exercise(listOf(notice), 1)

    @Test
    fun `a report joined to the latest compaction still reads only the outcome`() =
        exercise(listOf(summary, notice), 1)

    @Test
    fun `a human asking beside the notification keeps the requested history`() =
        exercise(listOf(notice, "Read the last twenty messages."), 20)

    @Test
    fun `a quote in the summary cannot narrow a user read`() = exercise(listOf(summary + notice, "Show me more"), 20)

    @Test
    fun `a second MCP read of a completed child reuses this notification result`() =
        exercise(listOf(notice), null, repeatRead = true)

    private fun exercise(texts: List<String>, limit: Int?, repeatRead: Boolean = false) = chat { desktop, agy ->
        runBlocking {
            val history = messages(texts)
            val response = desktop.sendMessages(history, tools = tools)
            assertTrue(agy.given(0).joinToString().contains(texts.last()))
            val pending = async(Dispatchers.IO) { agy.callTool(read, arguments) }
            assertEquals("", response.rest())
            val input = Json.parseToJsonElement(response.arguments.toString()).jsonObject
            val call = JsonObject(response.calls.single() + ("input" to input))
            val answer = desktop.sendMessages(callback(history, call), tools = tools)
            assertEquals(outcome, pending.await())
            if (repeatRead) assertEquals(outcome, agy.callTool(read, arguments, 2))
            agy.says(0, 0, "Ledger returned CEDAR")
            agy.ends(0, 1)
            assertEquals("Ledger returned CEDAR", answer.rest())
            assertTrue(answer.calls.isEmpty())
            if (limit != null) assertEquals(limit.toString(), input.getValue("limit").toString())
        }
    }

    private fun messages(texts: List<String>) = buildJsonArray {
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                texts.forEach { addJsonObject { put("type", "text"); put("text", it) } }
            }
        }
        addJsonObject { put("role", "system"); put("content", "Project environment") }
    }

    private fun callback(history: JsonArray, call: JsonObject) = buildJsonArray {
        history.forEach { add(it) }
        addJsonObject { put("role", "assistant"); putJsonArray("content") { add(call) } }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", call.getValue("id"))
                    put("content", outcome)
                }
            }
        }
    }
}
