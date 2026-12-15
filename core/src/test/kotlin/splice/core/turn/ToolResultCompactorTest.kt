package splice.core.turn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonWire

class ToolResultCompactorTest {
    @Test
    fun `whitespace changes only on opt-in and precedes accounting`() {
        val text = "a  b\t  \r\n  \n\n\n c    d\t\t\t\t!\t"
        assertEquals(CompactedText(text, false, 0), ToolResultCompactor.compact(text, ToolSurfacePolicy()))
        val policy = ToolSurfacePolicy(compactToolResults = true, maxToolResultBytes = 15)
        assertEquals(CompactedText("a  b\n\n c d !", true, 0), ToolResultCompactor.compact(text, policy))
        assertFalse(ToolResultCompactor.compact("", policy).modified)
    }

    @Test
    fun `even tiny budgets include the marker and never cut a code point`() {
        val text = "é🍎字A".repeat(12)
        val size = text.encodeToByteArray().size
        for (limit in 1..size) {
            val policy = ToolSurfacePolicy(maxToolResultBytes = limit)
            val result = ToolResultCompactor.compact(text, policy)
            val actual = result.text
            assertTrue(JsonWire.byteSize(actual) <= limit)
            assertEquals(actual, actual.encodeToByteArray(throwOnInvalidSequence = true).decodeToString())
            assertFalse('�' in actual)
            assertEquals(limit != size, result.modified)
            if (limit == size) {
                assertEquals(CompactedText(text, false, 0), result)
            } else if ('\n' in actual) {
                val kept = actual.substringBefore('\n')
                assertTrue(text.startsWith(kept))
                val omitted = size - kept.encodeToByteArray().size
                assertEquals(omitted, result.omittedBytes)
                assertEquals("$kept\n[… omitted $omitted bytes …]", actual)
            } else {
                assertTrue("[… omitted …]".startsWith(actual))
                assertEquals(size, result.omittedBytes)
            }
        }
    }
}
