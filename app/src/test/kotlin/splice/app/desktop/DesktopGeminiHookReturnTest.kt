package splice.app.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URI

internal class DesktopGeminiHookReturnTest : GeminiTransportFixture() {
    @Test
    fun `force survives changed trailing instructions when agy resumes a tool without another hook`() =
        chat { desktop, agy ->
            val tools = buildJsonArray {
                addJsonObject {
                    put("name", "get_marker")
                    put("description", "Read a marker")
                    putJsonObject("input_schema") { put("type", "object") }
                }
            }
            val opening = buildJsonArray {
                addJsonObject { put("role", "user"); put("content", "Read the marker once and return it.") }
                addJsonObject { put("role", "system"); put("content", "Private project.") }
            }
            val first = desktop.sendMessages(opening, tools = tools)
            agy.given(0)
            runBlocking {
                val read = async(Dispatchers.IO) { markerResult(agy) }
                assertEquals("", first.rest())
                val tool = first.calls.single()
                assertEquals("get_marker", tool.getValue("name").jsonPrimitive.content)
                val phone = SignedPhone(tempDir, desktop.gemini)
                phone.hand("next")
                repeat(2) { phone.hand("now") }
                phone.cannotBeSettledByMod()

                val note = "Local project. No remaining tasks."
                val callback = buildJsonArray {
                    opening.forEach { add(it) }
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
                                put("content", "BIRCH")
                            }
                        }
                    }
                    addJsonObject { put("role", "system"); put("content", note) }
                }
                val reply = desktop.sendMessages(callback, tools = tools)
                val result = read.await()
                assertTrue("BIRCH" in result, result)
                // The original prompt resumes immediately. Only a new session/prompt runs PreInvocation.
                agy.says(1, 0, "Corrected")
                agy.says(0, 0, "BIRCH")
                assertEquals("Corrected", reply.until(1), reply.failure)
                assertEquals(listOf(phone.text), agy.given(1))
                val received = listOf(result, agy.hook(1)).joinToString("\n")
                assertEquals(1, Regex.fromLiteral(note).findAll(received).count(), received)
                agy.ends(1, 1)
                assertEquals("Corrected", reply.rest())
                assertEquals("", reply.failure)
                assertTrue(reply.calls.isEmpty())
                phone.entered()
                phone.hand("now")
                phone.entered()
                agy.assertSingleOwner(2)
            }
        }

    /** A note can be a second MCP content item. Observe all items returned to the original caller. */
    private fun markerResult(agy: Agy): String {
        val server = agy.opening().getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
        val auth = server.getValue("headers").jsonArray.single().jsonObject.getValue("value").jsonPrimitive.content
        val http = URI(server.getValue("url").jsonPrimitive.content).toURL().openConnection() as HttpURLConnection
        http.requestMethod = "POST"
        http.doOutput = true
        http.readTimeout = 20_000
        http.setRequestProperty("Authorization", auth)
        http.setRequestProperty("Content-Type", "application/json")
        val rpc = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_marker","arguments":{}}}"""
        http.outputStream.use { it.write(rpc.encodeToByteArray()) }
        val body = http.inputStream.bufferedReader().use { it.readText() }
        val result = Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject
        assertTrue(result["isError"]?.jsonPrimitive?.content != "true", body)
        return result.getValue("content").jsonArray.joinToString("\n") {
            it.jsonObject.getValue("text").jsonPrimitive.content
        }
    }
}
