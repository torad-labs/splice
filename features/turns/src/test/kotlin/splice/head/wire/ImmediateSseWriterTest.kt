// Pins the flush-per-frame contract (the lull-bug fix, HeadServerLoadTest 2026-07-18): every
// written frame is pushed to the client immediately — a frame must NEVER wait for the next write
// to become visible. flush() is a safe final push for the turn's finally-block.
package splice.head.wire

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ImmediateSseWriterTest {

    @Test
    fun `every frame is written and flushed in the same call`() {
        val written = mutableListOf<String>()
        val pushed = mutableListOf<List<String>>() // what had been written by each flush
        val w = ImmediateSseWriter(
            writeRaw = { written.add(it) },
            flushRaw = { pushed.add(written.toList()) },
        )
        w.write("a")
        assertEquals(listOf(listOf("a")), pushed)
        w.write("bb")
        assertEquals(listOf(listOf("a"), listOf("a", "bb")), pushed)
        w.write("ccc")
        assertEquals(listOf(listOf("a"), listOf("a", "bb"), listOf("a", "bb", "ccc")), pushed)

        // finally-block belt-and-suspenders: one more push, never a lost frame.
        w.flush()
        assertEquals(4, pushed.size)
        assertEquals(listOf("a", "bb", "ccc"), pushed.last())
    }
}
