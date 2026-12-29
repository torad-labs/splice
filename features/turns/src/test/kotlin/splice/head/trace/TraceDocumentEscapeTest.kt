// NEW: a Unicode escape in a captured body is four hexadecimal digits, as JSON has it: a signed number is refused, never
// read as a character the client did not send.
package splice.head.trace

import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class TraceDocumentEscapeTest {
    @Test
    fun `an escape with a sign in it is refused`(@TempDir dir: Path) {
        listOf("+041", "-001").forEach { digits ->
            val (status, body) = TraceDocumentPages(dir.resolve(digits), """{"text":"\u$digits"}""").page("/text")
            assertNotEquals(HttpStatusCode.OK, status, body)
        }
    }

    @Test
    fun `an escape of four hexadecimal digits reads as its character`(@TempDir dir: Path) {
        val (status, body) = TraceDocumentPages(dir, """{"text":"\u00e9\u00E9"}""").page("/text")
        assertEquals(HttpStatusCode.OK, status, body)
        assertTrue("éé" in body, body)
    }
}
