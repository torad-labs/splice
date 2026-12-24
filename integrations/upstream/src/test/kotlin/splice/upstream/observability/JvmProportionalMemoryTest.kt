// The daemon's proportional memory costs the kernel a walk of every page it maps, so one reading stands for a minute:
// what the runtime page and the exporters show is that reading, then the next minute's.
package splice.upstream.observability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.ElapsedClock
import java.nio.file.Files
import java.nio.file.Path

class JvmProportionalMemoryTest {

    @TempDir
    lateinit var dir: Path

    private var now = 0L

    @Test
    fun `a reading stands for a minute, and the next one shows what the process maps then`() {
        val rollup = dir.resolve("smaps_rollup")
        val memory = JvmProportionalMemory(rollup, ElapsedClock { now })
        Files.writeString(rollup, rollup(kib = 100))
        assertEquals(102_400L, memory.bytes())

        Files.writeString(rollup, rollup(kib = 200))
        now = 59_999
        assertEquals(102_400L, memory.bytes(), "within the minute")
        now = 60_000
        assertEquals(204_800L, memory.bytes(), "a minute later")
    }

    @Test
    fun `a system with no rollup has no figure`() {
        assertNull(JvmProportionalMemory(dir.resolve("absent"), ElapsedClock { now }).bytes())
    }

    /** The kernel's rollup, down to the line that is read. */
    private fun rollup(kib: Long): String =
        "00400000-7ffd1000 ---p 00000000 00:00 0                      [rollup]\n" +
            "Rss:              300 kB\nPss:              $kib kB\n"
}
