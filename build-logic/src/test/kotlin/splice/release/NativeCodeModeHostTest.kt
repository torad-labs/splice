// The red-green proof that a platform's directory holds the host built for that platform.
package splice.release

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream

class NativeCodeModeHostTest(@param:TempDir private val dir: Path) {
    /** Stages a linux-amd64 host whose manifest names [target], and returns the staged manifest. */
    private fun stage(target: String): Path {
        val host = "host".toByteArray()
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(host))
        val native = Files.createDirectories(dir.resolve("native/linux-amd64"))
        Files.writeString(native.resolve("host.properties"), "protocolVersion=1\ntarget=$target\nsha256=$sha256\n")
        GZIPOutputStream(Files.newOutputStream(native.resolve("codex-code-mode-host.gz"))).use { it.write(host) }
        Files.writeString(dir.resolve("native/LICENSE"), "license")
        val task = ProjectBuilder.builder().withProjectDir(dir.toFile()).build()
            .tasks.register("stageHost", NativeCodeModeHost::class.java).get()
        task.artifacts.set(dir.resolve("native").toFile())
        task.platforms.set(listOf("linux-amd64"))
        task.destination.set(dir.resolve("out").toFile())
        task.stage()
        return dir.resolve("out/splice/codemode/native/linux-amd64/host.properties")
    }

    @Test
    fun `a host built for its platform is staged`() {
        val staged = Files.readString(stage("x86_64-unknown-linux-musl"))
        assertTrue("target=x86_64-unknown-linux-musl" in staged, staged)
    }

    @Test
    fun `RED a host built for another platform is refused, naming both`() {
        val refused = assertThrows(IllegalStateException::class.java) { stage("aarch64-apple-darwin") }
        val message = refused.message.orEmpty()
        assertTrue("linux-amd64" in message && "aarch64-apple-darwin" in message, message)
    }
}
