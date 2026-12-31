package splice.app.desktop

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.app.control.gateway.StubServedProvider
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.model.ModelEntry
import splice.head.GatewayTurn

internal class DesktopGeminiHandoverTest : GeminiTransportFixture() {
    @Test
    fun `switching from GPT to Gemini and back after two compactions preserves only the active conversation`() {
        val gpt = HandoverGpt()
        chat(tempDir, serving = ServingProviders { listOf(gpt) }, images = true) { desktop, agy ->
            val archive = listOf(summary("Obsolete draft"), message("assistant", "Archived approval"))
            val current = listOf(summary("Keep the blue diagram"), message("user", REPORT))
            val partial = desktop.sendMessages(JsonArray(current), model = GPT).rest()
            assertEquals("The left edge is", partial)
            val active = current + message("assistant", partial) + correction()
            val reply = desktop.sendMessages(JsonArray(archive + active))
            val prompt = agy.blocks(0)
            val hook = agy.hook(0)
            agy.says(0, 0, "Two blue edges")
            agy.ends(0, 1)
            val answer = reply.rest()
            assertEquals("Two blue edges", answer)
            val returned = active + message("assistant", answer) + message("user", "Compare the edges.  ")
            val back = desktop.sendMessages(JsonArray(archive + returned), model = GPT)
            assertEquals("Both edges match", back.rest())

            assertFalse("Obsolete draft" in hook || "Archived approval" in hook, hook)
            for (text in listOf("Keep the blue diagram", REPORT, partial)) {
                assertEquals(1, hook.split(text).size - 1, hook)
            }
            assertFalse(QUESTION in hook || PNG in hook || INTERRUPTED.trimEnd() in hook, hook)
            val types = prompt.map { it.jsonObject.getValue("type").jsonPrimitive.content }
            assertEquals(listOf("text", "image", "text"), types)
            assertEquals(INTERRUPTED, prompt.first().jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("image/png", prompt[1].jsonObject.getValue("mimeType").jsonPrimitive.content)
            assertEquals(PNG, prompt[1].jsonObject.getValue("data").jsonPrimitive.content)
            assertEquals(QUESTION, prompt.last().jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals(JsonArray(returned), gpt.received.getValue("messages").jsonArray)
        }
    }

    private fun summary(text: String) = buildJsonObject {
        put("role", "user")
        put("isCompactSummary", true)
        put("content", text)
    }

    private fun message(role: String, text: String) = buildJsonObject {
        put("role", role)
        put("content", text)
    }

    private fun correction() = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            addJsonObject { put("type", "text"); put("text", INTERRUPTED) }
            addJsonObject {
                put("type", "image")
                putJsonObject("source") {
                    put("type", "base64")
                    put("media_type", "image/png")
                    put("data", PNG)
                }
            }
            addJsonObject { put("type", "text"); put("text", QUESTION) }
        }
    }
}

private class HandoverGpt : ServedProvider by StubServedProvider(
    "codex",
    "chatgpt-oauth",
    true,
    false,
    listOf(ModelEntry("gpt-6.2", contextWindow = 400_000)),
) {
    @Volatile
    lateinit var received: JsonObject

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        received = Json.parseToJsonElement(turn.body.decodeToString()).jsonObject
        val answer = if ("Two blue edges" in received.toString()) "Both edges match" else "The left edge is"
        val delta = """{"type":"content_block_delta","delta":{"type":"text_delta","text":"$answer"}}"""
        call.respondText("data: $delta\n\ndata: {\"type\":\"message_stop\"}\n\n", ContentType.Text.EventStream)
    }
}

private const val GPT = "claude-codex--gpt-6.2"
private const val REPORT = "<system-reminder>Session report: the border is unfinished.</system-reminder>"
private const val INTERRUPTED = "[Request interrupted by user]\n"
private const val QUESTION = "Check the picture instead.   "
private const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
