// The red-green proof that a machine is given only a code-mode host it can run.
package splice.release

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class IsolatePlatformsTest {
    @Test
    fun `each supported machine ships its own host`() {
        assertEquals("linux-amd64", IsolatePlatforms.host("Linux", "amd64"))
        assertEquals("linux-aarch64", IsolatePlatforms.host("Linux", "aarch64"))
        assertEquals("darwin-aarch64", IsolatePlatforms.host("Mac OS X", "aarch64"))
        assertEquals("windows-amd64", IsolatePlatforms.host("Windows 11", "amd64"))
    }

    @Test
    fun `an Intel Mac ships no host, and a release built on one ships all four`() {
        assertEquals(emptyList<String>(), IsolatePlatforms.shipped(null, hosted = false, "Mac OS X", "x86_64"))
        assertEquals(IsolatePlatforms.every, IsolatePlatforms.shipped(true, hosted = false, "Mac OS X", "x86_64"))
    }
}
