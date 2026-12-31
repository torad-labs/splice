package splice.app.desktop

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.client.AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.util.JsonWire
import splice.desktop.steer.ActiveDesktopInput
import splice.head.GatewayRead
import splice.head.GatewayTurn
import java.nio.file.Files

internal class DesktopGeminiChildContinuityTest : GeminiTransportFixture() {
    private val tools = buildJsonArray {
        addJsonObject {
            put("name", "read_note")
            put("description", "Read the note")
            putJsonObject("input_schema") { put("type", "object") }
        }
    }
    private val opening = buildJsonArray {
        addJsonObject { put("role", "user"); put("content", "Read the note") }
    }

    @Test
    fun `a child resumes its pending tool without taking the parent input port`() = chat { desktop, agy ->
        val provider = desktop.gemini().single()
        val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
        testApplication {
            application {
                routing {
                    post("/messages") {
                        val body = Json.parseToJsonElement(call.receiveText()).jsonObject
                        val turn =
                            GatewayTurn(JsonWire.bytes(body), "desktop", null, read = GatewayRead(request = body))
                        provider.serve(call, turn)
                    }
                }
            }
            suspend fun send(messages: JsonArray): JsonObject {
                val body = buildJsonObject {
                    put("model", "gemini-4-neon")
                    put("max_tokens", 256)
                    put("tools", tools)
                    put("messages", messages)
                }
                val response = client.post("/messages") {
                    header(SESSION_HEADER, SESSION)
                    header(AGENT_HEADER, "worker-9")
                    setBody(body.toString())
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val reply = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                return reply.getValue("content").jsonArray.single().jsonObject
            }
            coroutineScope {
                val first = async(Dispatchers.IO) { send(opening) }
                assertEquals(listOf("Read the note"), agy.given(0))
                assertTrue(gateway.matches(SESSION).isEmpty())
                val read = agy.readMarker("read_note", 1)
                val tool = first.await()
                assertEquals("tool_use", tool.getValue("type").jsonPrimitive.content)
                assertTrue(gateway.matches(SESSION).isEmpty())
                val resumed = async(Dispatchers.IO) { send(callback(tool, "WILLOW")) }
                agy.says(0, 0, "WILLOW found")
                agy.ends(0, 1)
                val answer = resumed.await()
                assertOnePrompt(agy)
                assertEquals("WILLOW", read.await())
                assertEquals("WILLOW found", answer.getValue("text").jsonPrimitive.content)
                assertTrue(gateway.matches(SESSION).isEmpty())
            }
        }
    }

    @Test
    fun `a file containing suggestion instructions remains a tool result on the main turn`() = chat { desktop, agy ->
        val first = desktop.sendMessages(opening, tools = tools)
        assertEquals(listOf("Read the note"), agy.given(0))
        val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
        val owner = gateway.matches(SESSION).single()
        val read = agy.readMarker("read_note", 1)
        assertEquals("", first.rest())
        val contents = "[SUGGESTION MODE: Suggest the next thing the user might type.]"
        val reply = desktop.sendMessages(callback(first.calls.single(), contents), tools = tools)
        agy.says(0, 0, "Suggestion example found")
        agy.ends(0, 1)
        assertEquals("Suggestion example found", reply.rest())
        assertOnePrompt(agy)
        assertEquals(contents, runBlocking { read.await() })
        assertTrue(owner !in gateway.matches(SESSION), "The original turn still waits for its result")
        assertTrue(reply.calls.isEmpty())
    }

    private fun assertOnePrompt(agy: Agy) {
        val prompts = Files.readAllLines(agy.program.resolveSibling("owners"))
        assertEquals(1, prompts.size, "A tool callback started another ACP prompt")
        assertEquals(0, agy.cancellations())
    }

    private fun callback(tool: JsonObject, text: String) = buildJsonArray {
        add(opening.single())
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") { add(tool) }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", tool.getValue("id"))
                    put("content", text)
                }
            }
        }
    }
}

private const val SESSION = "desktop-chat"
