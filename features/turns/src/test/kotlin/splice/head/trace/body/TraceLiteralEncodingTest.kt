// A trace literal is the JSON string of a body, encoded to the exact bytes a reader decodes.
package splice.head.trace.body

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class TraceLiteralEncodingTest {
    @Test
    fun `escapes lone surrogates and boundary pairs keep exact encoded bytes`() {
        val text = "x".repeat(4095) + "🧭\"\\\n\r\t\b\u000c\u0000\uD800Ω東京"
        val expected = "\"" + "x".repeat(4095) + "🧭\\\"\\\\\\n\\r\\t\\b\\f\\u0000\\ud800Ω東京\""
        assertArrayEquals(expected.toByteArray(), encoded(text))
    }

    /** [text]'s literal, a block at a time as its chunker takes it. */
    private fun encoded(text: String): ByteArray {
        val bytes = ByteArray(text.length * UNICODE_ESCAPE_BYTES + 2)
        val literal = TraceLiteral(text, bytes)
        var filled = 0
        while (literal.next <= text.length) filled = literal.block(literal.next, filled)
        return bytes.copyOf(filled)
    }
}
