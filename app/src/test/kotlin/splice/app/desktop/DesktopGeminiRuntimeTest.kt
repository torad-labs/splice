package splice.app.desktop

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.client.SESSION_HEADER
import splice.core.util.JsonWire
import splice.head.GatewayRead
import splice.head.GatewayTurn

internal class DesktopGeminiRuntimeTest : GeminiTransportFixture() {
    private fun turn(body: JsonObject, parsed: Boolean) = GatewayTurn(
        JsonWire.bytes(body),
        "desktop",
        null,
        read = GatewayRead(request = body.takeIf { parsed }),
    )

    private fun edit(description: String) = Json.parseToJsonElement(
        """{"model":"gemini-4-neon","max_tokens":256,
        "tools":[{"name":"edit_draft","description":"$description","input_schema":{"type":"object"}}],
        "messages":[{"role":"user","content":"Apply the edit"}]}""",
    ).jsonObject

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an edit whose callback was lost stays guarded when its description changes`(refresh: Boolean) {
        val original = "Edit the draft"
        val id = attempt(edit(original), previous = null)
        attempt(edit(if (refresh) "Edit the current draft" else original), id)
    }

    // Each attempt opens a fresh gateway over the same state. The first process exits after
    // Desktop received the tool call, before the client can tell Splice whether the edit ran.
    private fun attempt(body: JsonObject, previous: String?): String {
        var id = ""
        chat { desktop, agy ->
            val provider = desktop.gemini().single()
            testApplication {
                application {
                    routing { post("/messages") { provider.serve(call, turn(body, parsed = previous == null)) } }
                }
                coroutineScope {
                    val answer = async(Dispatchers.IO) {
                        val response = client.post("/messages") { header(SESSION_HEADER, "draft-session") }
                        assertEquals(HttpStatusCode.OK, response.status)
                        Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("content").jsonArray
                    }
                    assertEquals(listOf("Apply the edit"), agy.given(0))
                    val edit = agy.readMarker("edit_draft", 1)
                    // Either Desktop receives another tool_use, or the bridge answers the MCP caller itself.
                    val recovered = select<String?> {
                        answer.onAwait { null }
                        edit.onAwait { it }
                    }
                    if (recovered != null) {
                        agy.says(0, 0, "Checking the earlier edit")
                        agy.ends(0, 1)
                    }
                    val blocks = answer.await().map { it.jsonObject }
                    val calls = blocks.filter { it["type"]?.jsonPrimitive?.content == "tool_use" }
                    if (previous == null) {
                        val call = calls.single()
                        assertEquals("edit_draft", call.getValue("name").jsonPrimitive.content)
                        id = call.getValue("id").jsonPrimitive.content
                    } else {
                        assertTrue(calls.isEmpty(), "Desktop received the same unresolved edit twice")
                        assertTrue(previous in recovered.orEmpty(), "MCP did not identify the outstanding edit")
                        assertTrue(blocks.any { previous in it["text"]?.jsonPrimitive?.content.orEmpty() })
                    }
                }
            }
        }
        return id
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `count and send keep an explicit mixed summary and discard its archive`(parsed: Boolean) =
        chat(tempDir, images = true) { desktop, agy ->
            val provider = desktop.gemini().single()
            val active = """{"role":"user","isCompactSummary":true,"content":[
                {"type":"text","text":"Current revision is amber"},
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PIXEL"}}]},
                {"role":"assistant","content":"Understood"},
                {"role":"user","content":"Continue  "}"""
            val archive = """{"role":"user","isCompactSummary":true,"content":"Obsolete revision is pink"},"""
            fun request(messages: String) = Json.parseToJsonElement(
                """{"model":"gemini-4-neon","max_tokens":256,"messages":[$messages]}""",
            ).jsonObject
            val incoming = turn(request(archive + active), parsed)
            testApplication {
                application {
                    routing {
                        post("/count") { provider.countTokens(call, incoming) }
                        post("/messages") { provider.serve(call, incoming) }
                    }
                }
                val count = Json.parseToJsonElement(client.post("/count").bodyAsText()).jsonObject
                coroutineScope {
                    val reply = async(Dispatchers.IO) { client.post("/messages") }
                    val prompt = agy.given(0)
                    val history = agy.hook(0)
                    agy.says(0, 0, "Amber")
                    agy.ends(0, 1)
                    assertEquals(HttpStatusCode.OK, reply.await().status)
                    assertEquals(listOf("Continue  "), prompt)
                    assertTrue("Current revision is amber" in history)
                    assertFalse("Obsolete revision is pink" in history, "Old summary reached Gemini")
                    assertEquals((JsonWire.byteSize(request(active)) / 4).toString(), count["input_tokens"].toString())
                }
            }
        }

    @Test
    fun `changing a reader schema on restart cannot reissue a pending append`() {
        fun tools(kind: String) = Json.parseToJsonElement(
            """[{"name":"append_note","description":"Append one entry","input_schema":{"type":"object"}},
                {"name":"read_marker","input_schema":{"type":"object","properties":{"key":{"type":"$kind"}}}}]""",
        ).jsonArray
        val request = listOf("Append one release note")
        var id = ""
        chat { desktop, agy ->
            val first = desktop.send(request, tools = tools("string"))
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 1)
            assertEquals("", first.rest())
            val call = first.calls.single()
            assertEquals("append_note", call.getValue("name").jsonPrimitive.content)
            id = call.getValue("id").jsonPrimitive.content
            assertTrue(id.isNotBlank() && pending.isActive)
        }
        chat { desktop, agy ->
            val retry = desktop.send(request, tools = tools("integer"))
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 2)
            runBlocking {
                val response = async(Dispatchers.IO) { retry.rest() }
                select<Unit> {
                    pending.onAwait { outcome ->
                        agy.says(0, 0, "Check the earlier append.")
                        agy.ends(0, 1)
                        assertTrue(id in outcome, outcome)
                    }
                    response.onAwait { }
                }
                val shown = response.await()
                assertTrue(retry.calls.isEmpty(), "An unrelated schema edit authorized a second append")
                assertTrue(id in shown, shown)
                assertEquals(listOf("message_stop"), retry.terminals)
            }
        }
    }

    @Test
    fun `the active summary image reaches the ACP prompt once after a later user message`() {
        chat(tempDir, images = true) { desktop, agy ->
            val messages = Json.parseToJsonElement(
                """[{"role":"user","isCompactSummary":true,"content":"Obsolete diagram"},
                    {"role":"user","isCompactSummary":true,"content":[
                      {"type":"text","text":"Use this diagram"},
                      {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PIXEL"}}]},
                    {"role":"assistant","content":"Understood"},
                    {"role":"user","content":"Describe it.  "}]""",
            ).jsonArray
            val reply = desktop.sendMessages(messages)
            val blocks = agy.blocks(0).map { it.jsonObject }
            agy.says(0, 0, "One pixel")
            agy.ends(0, 1)
            assertEquals("One pixel", reply.rest())
            val images = blocks.filter { it.getValue("type").jsonPrimitive.content == "image" }
            assertEquals(1, images.size, "Gemini must receive the image bytes exactly once")
            assertEquals("image/png", images.single().getValue("mimeType").jsonPrimitive.content)
            assertEquals(PIXEL, images.single().getValue("data").jsonPrimitive.content)
            val texts = blocks.mapNotNull { it["text"]?.jsonPrimitive?.content }
            assertEquals(1, texts.count { it == "Describe it.  " })
        }
    }
}

private const val PIXEL = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
