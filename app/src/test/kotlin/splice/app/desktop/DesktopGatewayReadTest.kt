package splice.app.desktop

import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonWire
import splice.head.GatewayRead
import splice.head.GatewayTurn

private const val MODEL = "claude-antigravity--gem-4-neon"

internal class DesktopGatewayReadTest : GeminiTransportFixture() {
    // Observe the map the gateway handed over. The bytes describe precisely the same object.
    private class Observed(source: JsonObject) : Map<String, JsonElement> by source {
        private val original = source
        var read = false
            private set

        override fun get(key: String): JsonElement? {
            if (key == "messages") read = true
            return original[key]
        }
    }

    private val question = "long input " + "é".repeat(32768) + " end  "
    private val active = """
        {"model":"gemini-4-neon","max_tokens":128,"messages":[
        {"role":"user","isCompactSummary":true,"content":"current summary"},
        {"role":"assistant","content":[{"type":"tool_use","id":"u1","name":"Read","input":{}}]},
        {"role":"user","content":[{"type":"tool_result","tool_use_id":"u1","content":"read result"},
        {"type":"text","text":"follow up"}]},
        {"role":"assistant","content":"finished"},
        {"role":"user","content":"$question"}]}
    """.trimIndent()
    private val request = Json.parseToJsonElement(
        active.replaceFirst("[", """[{"role":"user","content":"obsolete archive"},"""),
    ).jsonObject

    private fun turn(observed: Observed?) = GatewayTurn(
        JsonWire.bytes(request),
        "desktop",
        null,
        read = GatewayRead(asked = MODEL, request = observed?.let(::JsonObject)),
    )

    @Test
    fun count() = chat { desktop, _ ->
        val provider = desktop.gemini().single()
        val observed = Observed(request)
        testApplication {
            application {
                routing {
                    post("/parsed") { provider.countTokens(call, turn(observed)) }
                    post("/bytes") { provider.countTokens(call, turn(null)) }
                }
            }
            val parsed = client.post("/parsed").bodyAsText()
            assertEquals(client.post("/bytes").bodyAsText(), parsed)
            val count = Json.parseToJsonElement(parsed).jsonObject.getValue("input_tokens").jsonPrimitive.content
            assertEquals((JsonWire.bytes(Json.parseToJsonElement(active).jsonObject).size / 4).toString(), count)
            assertTrue(observed.read, "count ignored the gateway's parsed request")
        }
    }

    @Test
    fun sendParsed() = send(true)

    @Test
    fun sendBytes() = send(false)

    private fun send(parsed: Boolean) = chat { desktop, agy ->
        val provider = desktop.gemini().single()
        val observed = if (parsed) Observed(request) else null
        testApplication {
            application {
                routing { post("/messages") { provider.serve(call, turn(observed)) } }
            }
            coroutineScope {
                val answer = async(Dispatchers.IO) { client.post("/messages") }
                val prompt = agy.given(0)
                agy.says(0, 0, "received")
                agy.ends(0, 1)
                val response = answer.await()
                assertEquals(HttpStatusCode.OK, response.status)
                val reply = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(MODEL, reply.getValue("model").jsonPrimitive.content)
                assertEquals(listOf(question), prompt)
                val hook = agy.hook(0)
                assertTrue("current summary" in hook && "read result" in hook, hook)
                assertFalse("obsolete archive" in hook)
                if (observed != null) assertTrue(observed.read, "send ignored the gateway's parsed request")
            }
        }
    }
}
