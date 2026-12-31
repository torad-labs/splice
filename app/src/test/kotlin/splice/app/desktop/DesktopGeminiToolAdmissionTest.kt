package splice.app.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files

/** Exercise the Desktop HTTP door, the ACP process it opens and the MCP endpoint advertised to that process. */
internal class DesktopGeminiToolAdmissionTest : GeminiTransportFixture() {
    private val first = listOf("Check the draft")
    private val second = first + listOf("Ready", "Check again")
    private val third = second + listOf("Checked", "Continue")

    private fun tools(
        description: String = "Read the draft",
        type: String = "string",
        editable: Boolean = true,
    ): JsonArray = buildJsonArray {
        val names = if (editable) listOf("read_draft", "edit_draft") else listOf("read_draft")
        for (name in names) {
            addJsonObject {
                put("name", name)
                put("description", if (name == "read_draft") description else "Edit the draft")
                putJsonObject("input_schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("revision") { put("type", if (name == "read_draft") type else "string") }
                    }
                }
            }
        }
    }

    private fun Agy.answer(reply: Reply, turn: Int, text: String) {
        says(turn, 0, text)
        ends(turn, 1)
        assertEquals(text, reply.rest())
        assertTrue(reply.calls.isEmpty(), "Unexpected Desktop tool invocation")
    }

    private fun start(desktop: Desktop, agy: Agy) {
        val reply = desktop.send(first, tools = tools())
        assertEquals(first, agy.given(0))
        agy.answer(reply, 0, "Ready")
    }

    @Test
    fun `reordering declarations keeps the running prompt history and the saved session`() {
        val reversed = JsonArray(tools().reversed())
        chat { desktop, agy ->
            start(desktop, agy)
            val reply = desktop.send(second, tools = reversed)
            assertEquals(listOf(second.last()), agy.given(1))
            assertEquals("{}", agy.hook(1))
            agy.answer(reply, 1, "Checked")
        }
        chat { desktop, agy ->
            val reply = desktop.send(third, tools = tools())
            assertEquals(listOf(third.last()), agy.given(0))
            assertEquals("session/resume", agy.opening().getValue("method").jsonPrimitive.content)
            assertEquals("{}", agy.hook(0))
            agy.answer(reply, 0, "Done")
        }
    }

    @Test
    fun `restart resumes the last documented tools after a warm description change`() {
        val current = tools(description = "Read only the approved revision")
        chat { desktop, agy ->
            start(desktop, agy)
            val reply = desktop.send(second, tools = current)
            assertEquals(listOf(second.last()), agy.given(1))
            assertTrue("approved revision" in agy.hook(1))
            agy.answer(reply, 1, "Checked")
        }
        chat { desktop, agy ->
            val reply = desktop.send(third, tools = current)
            assertEquals(listOf(third.last()), agy.given(0))
            assertEquals("session/resume", agy.opening().getValue("method").jsonPrimitive.content)
            assertEquals("{}", agy.hook(0), "No repeated instructions or transcript replay")
            agy.answer(reply, 0, "Done")
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a different schema requires a fresh session`(restart: Boolean) {
        changedContract(restart, tools(type = "integer")) { agy ->
            assertEquals("session/new", agy.opening().getValue("method").jsonPrimitive.content)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `revoking edit access removes the MCP operation before the next answer`(restart: Boolean) {
        changedContract(restart, tools(editable = false)) { agy ->
            assertEquals("session/new", agy.opening().getValue("method").jsonPrimitive.content)
            assertTrue("not registered" in agy.callTool("edit_draft", "{}"))
        }
    }

    private fun changedContract(restart: Boolean, changed: JsonArray, inspect: (Agy) -> Unit) {
        if (restart) chat { desktop, agy -> start(desktop, agy) }
        chat { desktop, agy ->
            if (!restart) {
                start(desktop, agy)
                // A replacement process starts at turn zero in the same fixture directory.
                agy.archiveFirstPrompt()
                for (line in listOf("line.0.0", "line.0.1")) {
                    Files.move(agy.program.resolveSibling(line), agy.program.resolveSibling("old-$line"))
                }
            }
            val reply = desktop.send(second, tools = changed)
            assertEquals(listOf(second.last()), agy.given(0))
            inspect(agy)
            agy.answer(reply, 0, "Checked")
        }
    }
}
