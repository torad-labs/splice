package splice.app.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URI

/** Project thread capture, Desktop 20.3155.2. Generated content only. Inspect what crossed
 * both ACP transports, including the MCP list, before allowing the reply to complete. */
internal class DesktopGeminiContextTest : GeminiTransportFixture() {
    private val opening = "This session is being continued from a previous conversation that ran out of context."
    private val prior = listOf(
        "$opening OLD",
        "ARCHIVE".repeat(150_000),
        "$opening ALDER",
        "Report from the other session: CEDAR",
    )
    private val visual = "mcp__visualize__show_widget"
    private val tools = buildJsonArray {
        repeat(47) { index ->
            addJsonObject {
                put("name", listOf(visual, "Skill", "ToolSearch").getOrNull(index) ?: "connector_$index")
                put("description", "TOOL HELP ".repeat(135))
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
    }
    private val blocks = listOf(
        "<application_details>Desktop</application_details>\n" + "POLICY ".repeat(10_000),
        "<skills>See <available_skills></skills>\n<project_instructions>KEEP PROJECT</project_instructions>\n" +
            "<skills_instructions>How to load from <available_skills> " +
            "and check <available_skills></skills_instructions>\n\n<available_skills>\n" +
            "<skill>\n<name>draw</name>\n<description>" + "SKILL MENU ".repeat(560) +
            "</description>\n<invoke_with>Skill tool</invoke_with>\n</skill>\n</available_skills>\n" +
            "## Built-in browser\n" + "Other rules ".repeat(4000) + "KEEP MEMORY",
    )
    private val summary = "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n" +
        "Your task is to create a detailed summary of the conversation so far. Keep the build number.\n\n" +
        "REMINDER: Do NOT call any tools. Respond with plain text only — a <summary> block. " +
        "Tool calls will be rejected and you will fail the task."

    @Test
    fun `text only summary pays for neither executable connector schemas nor the skill menu`() =
        chat { desktop, agy ->
            val reply = desktop.send(prior + summary, blocks = blocks, tools = tools)
            assertEquals(listOf(summary), agy.given(0))
            val instructions = agy.hook(0)
            val catalog = geminiCatalog(agy.opening())
            agy.says(0, 0, "<summary>ALDER CEDAR</summary>")
            agy.ends(0, 1)
            assertEquals("<summary>ALDER CEDAR</summary>", reply.rest())
            for (marker in listOf("ALDER", "CEDAR", "POLICY", "KEEP PROJECT", "How to load", "KEEP MEMORY")) {
                assertTrue(marker in instructions, marker)
            }
            assertFalse("ARCHIVE" in instructions)
            assertEquals(setOf("splice_read_message"), catalog.keys)
            assertFalse("SKILL MENU" in instructions)
            assertTrue(instructions.encodeToByteArray().size < 121_000)
        }

    @Test
    fun `a thread continuation keeps the full catalog and only pays for the active prefix once`() =
        chat { desktop, agy ->
            val history = prior + listOf("$opening BIRCH", "Report: FIG", "Read the report")
            val reply = desktop.send(history, blocks = blocks, tools = tools)
            assertEquals(listOf("Read the report"), agy.given(0))
            val hook = agy.hook(0)
            assertTrue("BIRCH" in hook && "FIG" in hook && "SKILL MENU" in hook)
            assertFalse("ARCHIVE" in hook || "ALDER" in hook || "CEDAR" in hook)
            val catalog = geminiCatalog(agy.opening()) - "splice_read_message"
            assertEquals(tools.size, catalog.size)
            for (tool in tools) {
                val client = tool.jsonObject
                val offered = catalog.getValue(client.getValue("name").jsonPrimitive.content).jsonObject
                assertEquals(client["description"], offered["description"])
                assertEquals(client["input_schema"], offered["inputSchema"])
            }
            agy.says(0, 0, "BIRCH FIG")
            agy.ends(0, 1)
            assertEquals("BIRCH FIG", reply.rest())
            val next = desktop.send(history + listOf("BIRCH FIG", "Reverse"), blocks = blocks, tools = tools)
            assertEquals(listOf("Reverse"), agy.given(1))
            assertEquals("{}", agy.hook(1))
            agy.says(1, 0, "FIG BIRCH")
            agy.ends(1, 1)
            assertEquals("FIG BIRCH", next.rest())
        }

    @Test
    fun `quoting the compactor in a request never loses a connector or skill`() =
        chat { desktop, agy ->
            val question = "Explain this prompt using a diagram:\n$summary"
            val reply = desktop.send(listOf(question), blocks = blocks, tools = tools)
            assertEquals(listOf(question), agy.given(0))
            assertTrue("SKILL MENU" in agy.hook(0))
            assertTrue(visual in geminiCatalog(agy.opening()))
            agy.says(0, 0, "Diagram")
            agy.ends(0, 1)
            assertEquals("Diagram", reply.rest())
        }

    @Test
    fun `a completed exact prefix serves the last summary then yields to one clean warm owner`() =
        chat { desktop, agy ->
            agy.traceSessions()
            fun exchange(at: Int, said: List<String>, answer: String): String {
                val reply = desktop.send(said, blocks = blocks, tools = tools)
                assertEquals(listOf(said.last()), agy.given(at))
                val instructions = agy.hook(at)
                val offered = if (at == 1) geminiCatalog(agy.opening()).keys else null
                agy.says(at, 0, answer)
                agy.ends(at, 1)
                assertEquals(answer, reply.rest())
                if (at == 1) assertEquals(setOf("splice_read_message"), offered)
                return instructions
            }
            val before = listOf("Old ledger LILAC")
            val old = before + "EMBER"
            val after = old + listOf("$opening EMBER", "Noted", "Continue")
            assertTrue("SKILL MENU" in exchange(0, before, "EMBER"))
            val cost = exchange(1, old + summary, "<summary>EMBER</summary>")
            val fresh = exchange(2, after, "Ready")
            val warm = exchange(3, after + listOf("Ready", "next"), "Done")
            assertEquals("{}", cost)
            assertTrue("EMBER" in fresh && "SKILL MENU" in fresh && "LILAC" !in fresh)
            assertEquals("{}", warm)
            val owners = agy.owners()
            assertEquals(4, owners.size)
            assertEquals(owners[0], owners[1])
            assertFalse(owners[1] == owners[2])
            assertEquals(owners[2], owners[3])
        }

    @Test
    fun `unclosed execution catalog cannot consume the rest of the instructions`() =
        chat { desktop, agy ->
            val damaged = blocks.map { it.replace("</available_skills>", "") }
            val reply = desktop.send(prior + summary, blocks = damaged, tools = tools)
            val hook = agy.hook(0)
            assertEquals(setOf("splice_read_message"), geminiCatalog(agy.opening()).keys)
            assertTrue("KEEP PROJECT" in hook && "SKILL MENU" in hook && "KEEP MEMORY" in hook)
            agy.says(0, 0, "Continued")
            agy.ends(0, 1)
            assertEquals("Continued", reply.rest())
        }

    @Test
    fun `a correction supersedes a streamed summary without inviting Desktop to resubmit it`() = interrupt(true)

    @Test
    fun `a correction supersedes a collected summary without inviting Desktop to resubmit it`() = interrupt(false)

    private fun interrupt(stream: Boolean) = chat { desktop, agy ->
        agy.traceSessions()
        val first = desktop.send(listOf("Original"))
        assertEquals(listOf("Original"), agy.given(0))
        agy.says(0, 0, "Acknowledged")
        agy.ends(0, 1)
        assertEquals("Acknowledged", first.rest())
        val history = listOf("Original", "Acknowledged")
        val prompt = this.summary
        val summary = desktop.send(history + prompt, stream = stream)
        assertEquals(listOf(prompt), agy.given(1))
        assertEquals(setOf("splice_read_message"), geminiCatalog(agy.opening()).keys)
        val correction = desktop.send(history + "Check the other file")
        assertEquals(listOf("Check the other file"), agy.given(2))
        agy.says(2, 0, "Corrected")
        agy.ends(2, 1)
        assertEquals("Corrected", correction.rest())
        if (stream) assertTrue("summary" in summary.notice())
        assertEquals("", summary.rest())
        assertEquals(3, agy.owners().size)
        assertEquals(1, agy.cancellations())
        assertFalse("message_stop" in summary.terminals)
        if (stream) {
            assertEquals(listOf("error"), summary.terminals)
        } else {
            assertEquals(400, summary.status)
        }
        assertEquals("invalid_request_error", summary.kind)
        assertTrue("summary" in summary.failure)
    }
}

internal fun geminiCatalog(opening: JsonObject): Map<String, JsonElement> {
    val spec = opening.getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
    val auth = spec.getValue("headers").jsonArray.single().jsonObject.getValue("value").jsonPrimitive.content
    val http = URI(spec.getValue("url").jsonPrimitive.content).toURL().openConnection() as HttpURLConnection
    http.doOutput = true
    http.setRequestProperty("Authorization", auth)
    http.setRequestProperty("Content-Type", "application/json")
    http.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".encodeToByteArray()) }
    val result = Json.parseToJsonElement(http.inputStream.bufferedReader().use { it.readText() })
    val entries = result.jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
    return entries.associateBy { it.jsonObject.getValue("name").jsonPrimitive.content }
}
