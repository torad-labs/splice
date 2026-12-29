// NEW: CW-1 — KeyReader from an injected InputStream. Split CSI across reads, and a
// lone ESC that must yield Escape without blocking forever.
package splice.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Duration

class KeyReaderTest {

    @Test
    fun `arrow CSI decodes to Up Down Right Left`() {
        assertEquals(Key.Up, readBytes(27, 91, 65))
        assertEquals(Key.Down, readBytes(27, 91, 66))
        assertEquals(Key.Right, readBytes(27, 91, 67))
        assertEquals(Key.Left, readBytes(27, 91, 68))
    }

    @Test
    fun `control bytes decode to named keys`() {
        assertEquals(Key.CtrlC, readBytes(3))
        assertEquals(Key.Enter, readBytes(13))
        assertEquals(Key.Enter, readBytes(10))
        assertEquals(Key.Space, readBytes(32))
        assertEquals(Key.Backspace, readBytes(127))
        assertEquals(Key.Backspace, readBytes(8))
        assertEquals(Key.Char(97), readBytes(97))
    }

    @Test
    fun `a CSI sequence split across two reads still yields Up`() {
        assertEquals(Key.Up, KeyReader(LateStream(byteArrayOf(27, 91, 65))).read())
    }

    @Test
    fun `a lone ESC yields Escape and does not block forever`() {
        // The keyboard stays open and says nothing more, as it does when a person presses Escape alone.
        PipedOutputStream().use { keyboard ->
            val open = PipedInputStream(keyboard)
            keyboard.write(27)
            assertTimeoutPreemptively(Duration.ofSeconds(30)) { assertEquals(Key.Escape, KeyReader(open).read()) }
        }
    }

    private fun readBytes(vararg bytes: Byte): Key =
        KeyReader(ByteArrayInputStream(bytes)).read()

    /** Each byte after the first is not there yet the first time it is looked for. */
    private class LateStream(bytes: ByteArray) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        private var looked = false
        override fun read(): Int {
            looked = false
            return inner.read()
        }
        override fun available(): Int = if (looked) inner.available() else 0.also { looked = true }
    }
}
