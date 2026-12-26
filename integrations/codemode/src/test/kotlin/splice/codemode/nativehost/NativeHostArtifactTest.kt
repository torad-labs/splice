// An unpack that fails partway, as on a nearly full /tmp, leaves nothing behind: every later script tries again, and
// each try used to keep its own partial copy of the host until the daemon ended.
package splice.codemode.nativehost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

class NativeHostArtifactTest {
    @Test
    fun `a failed unpack leaves no partial host behind`(@TempDir root: Path) {
        val unpacked = Files.createDirectory(root.resolve("tmp"))
        val payload = Files.write(root.resolve("host.gz"), cutShort())

        NativeHostArtifact(HostPayload(payload), unpacked).use { artifact ->
            repeat(2) { assertThrows(IOException::class.java) { artifact.resolve() } }

            assertEquals(0L, Files.list(unpacked).use { it.count() })
        }
    }

    @Test
    fun `an unpacked host stays until its artifact closes`(@TempDir root: Path) {
        val artifact = NativeHostArtifact(parent = root)
        val host = artifact.resolve()
        assertTrue(Files.isExecutable(host))
        assertTrue(host.startsWith(root))

        artifact.close()

        assertEquals(0L, Files.list(root).use { it.count() })
    }

    /** A gzip stream whose end is missing: its bytes unpack, and then the read fails. */
    private fun cutShort(): ByteArray {
        val whole = ByteArrayOutputStream()
        GZIPOutputStream(whole).use { it.write(ByteArray(1 shl 20)) }
        return whole.toByteArray().let { it.copyOf(it.size / 2) }
    }

    /** This build's own resources, with [payload] in place of the packed host. */
    private class HostPayload(private val payload: Path) : ClassLoader(Thread.currentThread().contextClassLoader) {
        override fun getResource(name: String): URL? =
            if (name.endsWith("/codex-code-mode-host.gz")) payload.toUri().toURL() else super.getResource(name)
    }
}
