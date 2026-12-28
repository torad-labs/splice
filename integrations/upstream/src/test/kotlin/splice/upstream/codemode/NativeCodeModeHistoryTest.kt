package splice.upstream.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NativeCodeModeHistoryTest {
    private val history = NativeCodeModeHistory()

    @Test
    fun `text is kept whole up to twelve thousand tokens and cut in the middle beyond them`() {
        val whole = "a".repeat(48_000)
        assertEquals(whole, history.text(whole))
        val half = "a".repeat(24_000)
        assertEquals("$half…1 tokens truncated…$half", history.text(whole + "a"))
    }
}
