// NEW: KimiDeviceIdentity pins — the five X-Msh-* headers and their sanitization (CJK and control characters
// stripped; blank result -> "unknown"; Ktor throws on a header value that holds either).
package splice.provider.kimi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KimiDeviceIdentityTest {

    @Test
    fun `headers carry the five X-Msh values and platform is splice`() {
        val id = KimiDeviceIdentity(
            version = "kt-1",
            rawHostname = "my-host",
            osName = "Mac OS X",
            osVersion = "14.6",
            osArch = "aarch64",
        )
        val headers = id.headers()
        assertEquals("splice", headers["X-Msh-Platform"])
        assertEquals("kt-1", headers["X-Msh-Version"])
        assertEquals("my-host", headers["X-Msh-Device-Name"])
        assertEquals("Mac OS X 14.6 aarch64", headers["X-Msh-Device-Model"])
        assertEquals("14.6", headers["X-Msh-Os-Version"])
    }

    @Test
    fun `header values keep their printable ASCII and a blank one becomes unknown`() {
        val id = KimiDeviceIdentity(
            rawHostname = "主机名", // pure CJK -> stripped to empty -> "unknown"
            osName = "Linux-测试",
            osVersion = "6.1",
            osArch = "x86_64",
        )
        val headers = id.headers()
        assertEquals("unknown", headers["X-Msh-Device-Name"])
        assertEquals("Linux- 6.1 x86_64", headers["X-Msh-Device-Model"]) // CJK stripped from os.name
        // every header value is Latin1-safe (Ktor requirement)
        assertTrue(headers.values.all { v -> v.all { it.code < 0x80 } })

        val broken = KimiDeviceIdentity(rawHostname = "my\r\nhost\t", osName = "", osVersion = "", osArch = "")
        assertEquals("myhost", broken.headers()["X-Msh-Device-Name"], "a line break would end the header")
        assertEquals("unknown", broken.headers()["X-Msh-Device-Model"], "two spaces name no model")
    }
}
