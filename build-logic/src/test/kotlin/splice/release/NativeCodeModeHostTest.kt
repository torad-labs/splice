// The red-green proof that a build ships a machine only a code-mode host it can run, and that a platform's directory holds the
// host built for that platform. One real build stages the hosts for every machine below.
package splice.release

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.testing.ScratchBuild
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream

private const val MAC_TARGET = "aarch64-apple-darwin"

/** The target each platform's host is built for, as the release publishes it. */
private val TARGETS = mapOf(
    "linux-amd64" to "x86_64-unknown-linux-musl",
    "linux-aarch64" to "aarch64-unknown-linux-musl",
    "darwin-aarch64" to MAC_TARGET,
    "windows-amd64" to "x86_64-pc-windows-msvc",
)

private const val SCRIPT = """
fun stage(name: String, hosts: String, shipped: List<String>) =
    tasks.register<splice.release.NativeCodeModeHost>(name) {
        artifacts.set(file(hosts))
        platforms.set(shipped)
        destination.set(layout.buildDirectory.dir(name))
    }

fun developer(os: String, arch: String) = splice.release.IsolatePlatforms.shipped(null, false, os, arch)

stage("linuxIntel", "native", developer("Linux", "amd64"))
stage("linuxArm", "native", developer("Linux", "aarch64"))
stage("macArm", "native", developer("Mac OS X", "aarch64"))
stage("windowsIntel", "native", developer("Windows 11", "amd64"))
stage("macIntel", "native", developer("Mac OS X", "x86_64"))
stage("macIntelRelease", "native", splice.release.IsolatePlatforms.shipped(true, false, "Mac OS X", "x86_64"))
stage("wrongHost", "wrong", listOf("linux-amd64"))
"""

class NativeCodeModeHostTest(@param:TempDir private val dir: Path) {
    /** Pins a host for [platform] under [hosts] whose manifest says it is built for [target]. */
    private fun pin(hosts: String, platform: String, target: String) {
        val host = "host".toByteArray()
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(host))
        val native = Files.createDirectories(dir.resolve("$hosts/$platform"))
        Files.writeString(native.resolve("host.properties"), "protocolVersion=1\ntarget=$target\nsha256=$sha256\n")
        GZIPOutputStream(Files.newOutputStream(native.resolve("codex-code-mode-host.gz"))).use { it.write(host) }
        Files.writeString(dir.resolve("$hosts/LICENSE"), "license")
    }

    /** Each platform whose host the build staged for [machine], with the target the staged manifest names. */
    private fun staged(machine: String): Map<String, String> {
        val native = dir.resolve("build/$machine/splice/codemode/native").toFile()
        return native.listFiles().orEmpty().filter { it.isDirectory }.associate { platform ->
            val target = platform.resolve("host.properties").readLines().single { it.startsWith("target=") }
            platform.name to target.removePrefix("target=")
        }
    }

    @Test
    fun `a build ships each machine its own host, an Intel Mac none, and refuses a host built for another platform`() {
        TARGETS.forEach { (platform, target) -> pin("native", platform, target) }
        pin("wrong", "linux-amd64", MAC_TARGET)
        val own = mapOf(
            "linuxIntel" to "linux-amd64",
            "linuxArm" to "linux-aarch64",
            "macArm" to "darwin-aarch64",
            "windowsIntel" to "windows-amd64",
        )
        val machines = own.keys + "macIntel" + "macIntelRelease"

        val build = ScratchBuild(dir, NativeCodeModeHost::class.java, SCRIPT).run(machines + "wrongHost")

        val expected = own.mapValues { (_, platform) -> TARGETS.filterKeys { it == platform } } +
            mapOf("macIntel" to emptyMap<String, String>(), "macIntelRelease" to TARGETS)
        assertEquals(expected, machines.associateWith(::staged), build.output)
        assertTrue(Files.exists(dir.resolve("build/macIntel/splice/codemode/native/platforms")), build.output)
        assertEquals(1, build.status, build.output)
        val refusal = "The native host for linux-amd64 is built for $MAC_TARGET, not x86_64-unknown-linux-musl"
        assertTrue(refusal in build.output, build.output)
        assertEquals(emptyMap<String, String>(), staged("wrongHost"))
    }
}
