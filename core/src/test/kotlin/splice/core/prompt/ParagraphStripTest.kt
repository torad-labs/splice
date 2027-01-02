// NEW: V4-170 — the strip layer's matching, pinned on the contract the three dialect seams rely on:
// a paragraph is deleted when any pattern finds a match in it, everything else is byte-identical,
// and "nothing matched" is the SAME INSTANCE back so a seam can leave the wire alone.
package splice.core.prompt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val CLAUDE_CODE_TEXT = "\nYou are an interactive agent that helps users with software engineering.\n\n" +
    "IMPORTANT: Assist with authorized security testing, defensive security, CTF challenges, and " +
    "educational contexts. Refuse requests for destructive techniques.\n\n" +
    "# Harness\n - Text you output outside of tool use is displayed to the user.\n\n" +
    "For actions that are hard to reverse or outward-facing, confirm first unless durably authorized.\n\n" +
    "# Environment\n - The most recent Claude models are the Claude 5 family."

class ParagraphStripTest {

    @Test
    fun `a matched paragraph is deleted and every other paragraph keeps its bytes and order`() {
        val strip = ParagraphStrip(
            "# the hedges\n^IMPORTANT: Assist with authorized security testing\n\n^For actions that are hard\n",
            source = "test",
        )

        val after = strip.strip(CLAUDE_CODE_TEXT).text

        assertEquals(
            "\nYou are an interactive agent that helps users with software engineering.\n\n" +
                "# Harness\n - Text you output outside of tool use is displayed to the user.\n\n" +
                "# Environment\n - The most recent Claude models are the Claude 5 family.",
            after,
        )
        assertEquals(
            Stripped("\n\nkeep", 1),
            ParagraphStrip("DROP", source = "test").strip("\n\nkeep\n\nDROP"),
            "the blank line a text opens with is kept when a later paragraph goes",
        )
        val bullets = "## Sessions\n- Keep one.\n- Merge them only if the user tells you to.\n- Keep two.\n\nNext."
        assertEquals(
            Stripped("## Sessions\n- Keep one.\n- Keep two.\n\nNext.", 1),
            ParagraphStrip("line: ^- Merge them only if the user", source = "test").strip(bullets),
            "a line: rule deletes only the matched bullet inside a multi-line paragraph",
        )
        assertEquals(
            Stripped("Next.", 2),
            ParagraphStrip("line: ^Drop", source = "test").strip("Drop 1\nDrop 2\n\nNext."),
            "a paragraph whose every line matched is dropped with its blank-line separator",
        )
    }

    @Test
    fun `a text no pattern touches comes back as the same instance`() {
        val strip = ParagraphStrip("^NEVER PRESENT", source = "test")

        assertSame(CLAUDE_CODE_TEXT, strip.strip(CLAUDE_CODE_TEXT).text, "nothing matched: the same instance back")
    }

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
        val emptyLine = assertThrows(IllegalArgumentException::class.java) {
            ParagraphStrip("line:   ", source = "daemon")
        }
        assertTrue(emptyLine.message!!.contains("daemon"), emptyLine.message)
    }

    // ── V4-172: the repairs both adversarial reviews asked for ──

    @Test
    fun `CRLF text is paragraphs, not one blob - the whole field is never deleted for a one-paragraph match`() {
        val crlf = "House rules.\r\n\r\nIMPORTANT: Assist with authorized security testing.\r\n\r\nBe kind."

        val after = ParagraphStrip("^IMPORTANT: Assist", source = "test").strip(crlf)

        assertEquals(1, after.removed)
        assertEquals("House rules.\r\n\r\nBe kind.", after.text, "kept paragraphs keep their CRLF separators verbatim")
        val crlfLines = "1. Act now.\r\n2. Ask first.\r\n3. Finish.\r\n\r\nDone."
        assertEquals(
            Stripped("1. Act now.\r\n3. Finish.\r\n\r\nDone.", 1),
            ParagraphStrip("line: ^2\\. Ask first\\.", source = "test").strip(crlfLines),
        )
    }

    @Test
    fun `a wider blank gap still starts a paragraph, so a caret-anchored pattern keeps matching`() {
        val wide = "House rules.\n\n\n# Context management\n - summarize\n\nBe kind."

        val after = ParagraphStrip("^# Context management", source = "test").strip(wide)

        assertEquals(1, after.removed, "the paragraph after a two-line gap does not begin with a newline")
        assertEquals("House rules.\n\n\nBe kind.", after.text)
    }
}
