package splice.core.parse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SourceFieldsTest {
    private fun unknown(fields: String): List<String> =
        SourceFields().unknown(AnthropicParse.parseAnthropicBody("""{"model":"m","messages":[]$fields}""").raw)

    @Test
    fun `every field Claude Code 2_1_321 sends is known`() {
        val fields = ""","system":"s","tools":[],"metadata":{},"max_tokens":1,"stream":true,"thinking":{},""" +
            """"output_config":{},"context_management":{},"diagnostics":{}"""

        assertEquals(emptyList<String>(), unknown(fields))
    }

    @Test
    fun `a field splice has never read is unknown, whatever its name suggests, and a null one asks for nothing`() {
        assertEquals(listOf("client_telemetry"), unknown(""","client_telemetry":{},"sampling_seed":null"""))
    }

    @Test
    fun `a name is safe to print`() {
        assertEquals(listOf("a?b"), unknown(""","a\nb":1"""))
        assertEquals(listOf("x".repeat(64)), unknown(""","${"x".repeat(200)}":1"""))
    }
}
