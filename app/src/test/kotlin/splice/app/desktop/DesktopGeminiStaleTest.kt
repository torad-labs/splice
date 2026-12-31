package splice.app.desktop

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.desktop.steer.ActiveDesktopInput
import java.nio.file.Files

internal class DesktopGeminiStaleTest : GeminiTransportFixture() {
    private val tools = buildJsonArray {
        for (name in listOf("read_elm", "read_ash")) {
            addJsonObject {
                put("name", name)
                put("description", "Read one marker")
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
    }

    @Test
    fun `a delayed result from the prior turn cannot replace the paused Gemini owner or take its correction`() =
        chat { desktop, agy ->
            val old = completedTurn(desktop, agy)
            val next = buildJsonArray {
                old.forEach { add(it) }
                addJsonObject { put("role", "assistant"); put("content", "Elm recorded") }
                addJsonObject { put("role", "user"); put("content", "Read ash") }
            }
            val second = desktop.sendMessages(next, tools = tools)
            assertEquals(listOf("Read ash"), agy.given(1))
            val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
            val owner = gateway.matches("desktop-chat").single()
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next")
            val ash = agy.readMarker("read_ash", 2)
            assertEquals("", second.rest())
            val call = second.calls.single()
            assertEquals("read_ash", call.getValue("name").jsonPrimitive.content)

            // Replay A verbatim while B still owns a different, unresolved MCP call.
            val stale = desktop.sendMessages(old, tools = tools)
            val shown = stale.rest()
            assertEquals(2, Files.readAllLines(agy.program.resolveSibling("owners")).size)
            assertTrue(stale.calls.isEmpty())
            assertTrue(stale.failure.isNotBlank() || shown.isNotBlank())
            assertFalse("Elm recorded" in shown)
            assertSame(owner, gateway.matches("desktop-chat").single())
            assertTrue(owner.owns("photo"))
            assertTrue(ash.isActive)
            assertEquals(0, agy.cancellations())
            phone.cannotBeSettledByMod()

            phone.hand("now")
            val reply = desktop.sendMessages(callback(next, call, "ASH"), tools = tools)
            assertEquals("ASH", runBlocking { ash.await() })
            assertEquals(listOf(phone.text), agy.given(2))
            agy.says(2, 0, "Corrected")
            agy.ends(2, 1)
            assertEquals("Corrected", reply.rest())
            assertTrue(reply.calls.isEmpty())
            phone.entered()
            agy.assertSingleOwner()
        }

    private fun completedTurn(desktop: Desktop, agy: Agy): JsonArray {
        val first = buildJsonArray {
            addJsonObject { put("role", "user"); put("content", "Read elm") }
        }
        val reply = desktop.sendMessages(first, tools = tools)
        assertEquals(listOf("Read elm"), agy.given(0))
        val elm = agy.readMarker("read_elm", 1)
        assertEquals("", reply.rest())
        val call = reply.calls.single()
        assertEquals("read_elm", call.getValue("name").jsonPrimitive.content)
        val old = callback(first, call, "ELM")
        val resumed = desktop.sendMessages(old, tools = tools)
        assertEquals("ELM", runBlocking { elm.await() })
        agy.says(0, 0, "Elm recorded")
        agy.ends(0, 1)
        assertEquals("Elm recorded", resumed.rest())
        assertTrue(resumed.calls.isEmpty())
        return old
    }

    private fun callback(history: JsonArray, call: JsonObject, result: String) = buildJsonArray {
        history.forEach { add(it) }
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") { add(call) }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", call.getValue("id"))
                    put("content", result)
                }
            }
        }
    }
}
