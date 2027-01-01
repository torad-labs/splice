package splice.app.desktop

import kotlinx.serialization.json.Json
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
        "$opening OLD", "ARCHIVE".repeat(150_000), "$opening ALDER",
        "Report from the other session: CEDAR",
    )
    private val visual = "mcp__visualize__show_widget"
    private val tools = buildJsonArray {
        repeat(47) { index ->
            addJsonObject {
                put("name", if (index == 0) visual else "connector_$index")
                put("description", "TOOL HELP ".repeat(135))
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
    }
    private val blocks = listOf(
        "<application_details>Desktop</application_details>\n" + "POLICY ".repeat(10_000),
        "<skills>Use the listed skills</skills>\n<project_instructions>KEEP</project_instructions>\n" +
            "<skills_instructions>How to load</skills_instructions>\n\n<available_skills>\n" +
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
            val catalog = agy.catalog()
            agy.says(0, 0, "<summary>ALDER CEDAR</summary>")
            agy.ends(0, 1)
            assertEquals("<summary>ALDER CEDAR</summary>", reply.rest())
            for (marker in listOf("ALDER", "CEDAR", "POLICY", "KEEP", "KEEP MEMORY")) {
                assertTrue(marker in instructions, marker)
            }
            assertFalse("ARCHIVE" in instructions)
            assertEquals(listOf("splice_read_message"), catalog)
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
            assertEquals(48, agy.catalog().size)
            assertTrue(visual in agy.catalog())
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
            assertTrue(visual in agy.catalog())
            agy.says(0, 0, "Diagram")
            agy.ends(0, 1)
            assertEquals("Diagram", reply.rest())
        }

    private fun Agy.catalog(): List<String> {
        val spec = opening().getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
        val auth = spec.getValue("headers").jsonArray.single().jsonObject.getValue("value").jsonPrimitive.content
        val http = URI(spec.getValue("url").jsonPrimitive.content).toURL().openConnection() as HttpURLConnection
        http.doOutput = true
        http.setRequestProperty("Authorization", auth)
        http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".encodeToByteArray()) }
        val result = Json.parseToJsonElement(http.inputStream.bufferedReader().use { it.readText() })
        val entries = result.jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
        return entries.map { it.jsonObject.getValue("name").jsonPrimitive.content }
    }
}
