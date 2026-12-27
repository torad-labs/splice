// NEW: pins the shared tool-argument JSON parser used by Chat and Responses dialects.
package splice.upstream.sse

import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ToolInputJsonTest {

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
