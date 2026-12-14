// NEW: pins the shared tool-argument JSON parser used by Chat and Responses dialects.
package splice.upstream.sse

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ToolInputJsonTest {

    @Test
    fun `valid JSON returns the parsed element once without reporting an error`() {
        val parsed = ToolInputJson.parse("""{"answer":"ok"}""", "test.tool_args")
        val valid = parsed as? ToolInputParse.Valid
        assertTrue(valid != null)
        val obj = valid?.value as? JsonObject
        assertEquals("ok", obj?.get("answer")?.jsonPrimitive?.content)
        assertNull(ToolInputJson.invalidReason("""{"answer":"ok"}""", "test.tool_args"))
    }

    @Test
    fun `non-object JSON is valid at the shared parser layer so callers enforce object shape`() {
        val parsed = ToolInputJson.parse("[1,2]", "test.tool_args")
        assertTrue(parsed is ToolInputParse.Valid && parsed.value is JsonArray)
    }

    @Test
    fun `blank and malformed tool arguments return explicit invalid reasons`() {
        assertEquals(
            "empty arguments for an opened tool call",
            ToolInputJson.invalidReason("   ", "test.tool_args"),
        )
        assertEquals(
            "malformed JSON",
            ToolInputJson.invalidReason("{\"unterminated", "test.tool_args"),
        )
    }
}
