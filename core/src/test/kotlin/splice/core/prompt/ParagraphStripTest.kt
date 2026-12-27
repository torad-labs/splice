// NEW: V4-170 — the strip layer's matching, pinned on the contract the three dialect seams rely on:
// a paragraph is deleted when any pattern finds a match in it, everything else is byte-identical,
// and "nothing matched" is the SAME INSTANCE back so a seam can leave the wire alone.
package splice.core.prompt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ParagraphStripTest {

    @Test
    fun `a list of only comments and blank lines is a config error naming the layer`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            ParagraphStrip("# nothing here\n\n   \n", source = "project-head:/work/bot:boreal")
        }

        assertTrue(failure.message!!.contains("project-head:/work/bot:boreal"), failure.message)
        assertTrue(failure.message!!.contains("names no pattern"), failure.message)
    }

    @Test
    fun `a line that is not a regex is a config error naming the line`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            ParagraphStrip("^fine\n(unclosed", source = "head:boreal")
        }

        assertTrue(failure.message!!.contains("`(unclosed`"), failure.message)
        assertTrue(failure.message!!.contains("head:boreal"), failure.message)
    }

    // ── V4-172: the repairs both adversarial reviews asked for ──

    @Test
    fun `CRLF text is paragraphs, not one blob - the whole field is never deleted for a one-paragraph match`() {
        val crlf = "House rules.\r\n\r\nIMPORTANT: Assist with authorized security testing.\r\n\r\nBe kind."

        val after = ParagraphStrip("^IMPORTANT: Assist", source = "test").strip(crlf)

        assertEquals(1, after.removed)
        assertEquals("House rules.\r\n\r\nBe kind.", after.text, "kept paragraphs keep their CRLF separators verbatim")
    }

    @Test
    fun `a wider blank gap still starts a paragraph, so a caret-anchored pattern keeps matching`() {
        val wide = "House rules.\n\n\n# Context management\n - summarize\n\nBe kind."

        val after = ParagraphStrip("^# Context management", source = "test").strip(wide)

        assertEquals(1, after.removed, "the paragraph after a two-line gap does not begin with a newline")
        assertEquals("House rules.\n\n\nBe kind.", after.text)
    }
}
