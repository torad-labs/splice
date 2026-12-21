package splice.core.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LinuxProcStatTest {
    private fun record(text: String) = LinuxProcStat(text.toByteArray(Charsets.ISO_8859_1))

    @Test
    fun `a command can contain whitespace and what looks like another state and parent`() {
        val stat = record(
            "312 (a) Z 1 (\nb)) S  41\t42 43 44 -1 9 10 11 12 13 14 15 16 17 18 19 20 21 4294967297 23\n",
        )
        assertEquals('S', stat.state)
        assertEquals(41L, stat.parentPid)
        assertEquals(42L, stat.processGroup)
        assertEquals(-1L, stat.foregroundGroup)
        assertEquals(4_294_967_297L, stat.startTicks)
    }

    @Test
    fun `an unavailable later field does not erase earlier evidence`() {
        val short = record("8 (worker) X 0 7\n")
        assertEquals('X', short.state)
        assertEquals(0L, short.parentPid)
        assertEquals(7L, short.processGroup)
        assertNull(short.foregroundGroup)
        assertNull(short.startTicks)

        val malformed = record(
            "8 (worker) R bad 7 6 5 nope 9 10 11 12 13 14 15 16 17 18 19 20 21 9223372036854775808",
        )
        assertNull(malformed.parentPid)
        assertEquals(7L, malformed.processGroup)
        assertNull(malformed.foregroundGroup)
        assertNull(malformed.startTicks)
    }

    @Test
    fun `the kernel can report a birth at boot but not before it`() {
        val prefix = "1 (init) S 0 1 1 0 -1 9 10 11 12 13 14 15 16 17 18 19 20 21"
        assertEquals(0L, record("$prefix 0").startTicks)
        assertNull(record("$prefix -1").startTicks)
    }

    @Test
    fun `without the command boundary and a single state there is no trustworthy field position`() {
        for (prefix in listOf("", " (worker) R", "8 worker) R", "8 (worker R", "8 (worker) ZZ", "8 (worker)")) {
            val stat = record("$prefix 1 2 3 4 5 9 10 11 12 13 14 15 16 17 18 19 20 21 22")
            assertNull(stat.state, prefix)
            assertNull(stat.parentPid, prefix)
            assertNull(stat.startTicks, prefix)
        }
    }

    @Test
    fun `a command name that is not UTF-8 text still yields its record`() {
        val record = "7 (caf\u00e9) S 3 4 5 0 -1 9 10 11 12 13 14 15 16 17 18 19 20 21 99\n"
        // 0xE9 alone is not valid UTF-8, as a comm set by prctl or a legacy locale can be.
        val stat = LinuxProcStat(record.toByteArray(Charsets.ISO_8859_1))
        assertEquals('S', stat.state)
        assertEquals(3L, stat.parentPid)
        assertEquals(4L, stat.processGroup)
        assertEquals(99L, stat.startTicks)
    }
}
