// NEW: NoteBox display-width border alignment (cli-wizard CW-2).
package splice.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.CYAN
import splice.core.terminal.RESET

class NoteBoxTest {

    @Test
    fun `a cyan content line borders identically to the same line uncoloured`() {
        val plain = capture { NoteBox(it).render("note", listOf("hello world")) }
        val coloured = capture { NoteBox(it).render("note", listOf("$CYAN" + "hello world$RESET")) }
        assertEquals(visible(plain), visible(coloured))
        val row = "$CYAN│$RESET $CYAN" + "hello world$RESET $CYAN│$RESET"
        assertTrue(row in coloured.lines(), "the line keeps its colour inside the borders: $coloured")
        assertEquals(1, visible(plain).lines().filter { it.isNotEmpty() }.map { it.length }.toSet().size, plain)
        // 界 takes two columns and an accent written apart from its letter takes none, in a row or in the title.
        val wide = visible(capture { NoteBox(it).render("界", listOf("界", "cafe\u0301", "\uD83D\uDE80 up")) }).lines()
        assertEquals(listOf("╭─ 界 ──╮", "│ 界    │", "│ cafe\u0301  │", "│ \uD83D\uDE80 up │", "╰───────╯", ""), wide)
    }

    @Test
    fun `the title sits in the top rule`() {
        val rendered = visible(capture { NoteBox(it).render("heads", listOf("claudex")) })
        val rows = rendered.lines().filter { it.isNotEmpty() }
        assertTrue(rows.first().contains("─ heads "), rows.first())
        assertTrue(rows.last().startsWith("╰"), rows.last())
    }

    private fun capture(block: (Appendable) -> Unit): String {
        val buf = StringBuilder()
        block(buf)
        return buf.toString()
    }

    private fun visible(text: String): String = sgr.replace(text, "")

    private val sgr = Regex("\u001B\\[[0-9;]*m")
}
