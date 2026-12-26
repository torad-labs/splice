// What ktoml itself says of a file it refuses, which the reading of a broken splice.toml rests on: a line it cannot
// parse is named by a "Line N:" prefix, and a table that lacks a required key fails on its own, naming the key. A new
// ktoml that words either another way fails here, before a start loses the line or the part.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DecoderFailureTest {
    private fun refusal(text: String): String =
        assertThrows(IllegalArgumentException::class.java) { TopologyLoader.decode(text) }.message.orEmpty()

    private fun provider(key: String, lines: String) = "[providers.$key]\n$lines\n"

    private val whole = "dialect = \"openai-chat\"\nbase_url = \"https://a.invalid\"\nauth = { kind = \"api-key\" }"

    @Test
    fun `an unquoted value fails with its line first, and the quoted one decodes`() {
        val unquoted = provider("a", whole.replace("\"openai-chat\"", "openai-chat"))
        assertTrue(refusal(unquoted).startsWith("Line 2:"), refusal(unquoted))

        assertEquals(setOf("a"), TopologyLoader.decode(provider("a", whole)).providers.keys)
    }

    @Test
    fun `a missing required key fails, by name, when its provider is decoded alone`() {
        val lacking = provider("b", "dialect = \"openai-chat\"\nbase_url = \"https://b.invalid\"")
        val file = provider("a", whole) + lacking
        assertTrue("Missing required property <auth>" in refusal(file), refusal(file))

        val parts = ConfigParts(file)
        assertTrue("Missing required property <auth>" in refusal(parts.only("providers.b")))
        assertEquals(setOf("a"), TopologyLoader.decode(parts.only("providers.a")).providers.keys)
    }
}
