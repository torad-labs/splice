package splice.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SafeOverrideUrlTest {
    private val validator = SafeOverrideUrl()

    @Test
    fun `accepts HTTPS and loopback HTTP URLs`() {
        assertEquals(
            "https://releases.example.com/splice",
            validator.parse("https://releases.example.com/splice")?.toASCIIString(),
        )
        assertEquals(
            "http://127.0.0.1:8080/dl",
            validator.parse("http://127.0.0.1:8080/dl")?.toASCIIString(),
        )
        assertEquals(
            "http://localhost:9000/rates.tsv?v=1",
            validator.parse("http://localhost:9000/rates.tsv?v=1", allowQuery = true)?.toASCIIString(),
        )
    }

    @Test
    fun `rejects non-loopback HTTP, userinfo, fragment, disallowed query, and malformed URIs`() {
        assertNull(validator.parse("http://evil.example.com/splice"))
        assertNull(validator.parse("https://user:pass@releases.example.com/splice"))
        assertNull(validator.parse("https://releases.example.com/splice#frag"))
        assertNull(validator.parse("https://releases.example.com/splice?x=1", allowQuery = false))
        assertNull(validator.parse("https://bad host/splice"))
        assertNull(validator.parse("file:///etc/passwd"))
        assertNull(validator.parse("   "))
    }
}
