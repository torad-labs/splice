// The red-green proof that a build ships a machine only a code-mode host it can run, that a platform's directory holds the
// host built for that platform, and that a host is taken only from the archive its pin names. One real build stages the
// hosts for every machine below; a second shows the first one's downloads are enough.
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
import java.util.zip.GZIPInputStream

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
        cache.set(file("cache"))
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
stage("changedArchive", "changed", listOf("linux-amd64"))
stage("missingArchive", "missing", listOf("linux-amd64"))
"""

private fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

class NativeCodeModeHostTest(@param:TempDir private val dir: Path) {
    /** A release archive holding [platform]'s host, as the release publishes one. */
    private fun publish(platform: String): Path {
        val folder = Files.createDirectories(dir.resolve("release/$platform"))
        Files.writeString(folder.resolve("host"), "host of $platform")
        val archive = dir.resolve("release/$platform.tar.gz")
        val tar = ProcessBuilder("tar", "-czf", "$archive", "-C", "$folder", "host").inheritIO().start()
        assertEquals(0, tar.waitFor())
        return archive
    }

    /** Pins [platform]'s host under [hosts]: built for [target], in the archive at [origin] with [archiveSha256]. */
    private fun pin(hosts: String, platform: String, target: String, origin: Path, archiveSha256: String) {
        val native = Files.createDirectories(dir.resolve("$hosts/$platform"))
        Files.writeString(
            native.resolve("host.properties"),
            "protocolVersion=1\ntarget=$target\nsha256=${sha256("host of $platform".toByteArray())}\n" +
                "origin=${origin.toUri()}\narchiveSha256=$archiveSha256\n",
        )
        Files.writeString(dir.resolve("$hosts/LICENSE"), "license")
    }

    /** Each platform whose host the build staged for [machine], with the executable the staged payload holds. */
    private fun staged(machine: String): Map<String, String> {
        val native = dir.resolve("build/$machine/splice/codemode/native").toFile()
        return native.listFiles().orEmpty().filter { it.isDirectory }.associate { platform ->
            val payload = platform.resolve("codex-code-mode-host.gz").inputStream()
            platform.name to GZIPInputStream(payload).use { it.readBytes().decodeToString() }
        }
    }

    @Test
    fun `a build ships each machine its own host from the pinned archive, once downloaded, and refuses any other`() {
        val archives = TARGETS.keys.associateWith(::publish)
        TARGETS.forEach { (platform, target) ->
            val archive = archives.getValue(platform)
            pin("native", platform, target, archive, sha256(Files.readAllBytes(archive)))
        }
        val amd64 = archives.getValue("linux-amd64")
        val published = sha256(Files.readAllBytes(amd64))
        val pinned = "0".repeat(64)
        pin("wrong", "linux-amd64", MAC_TARGET, amd64, published)
        pin("changed", "linux-amd64", TARGETS.getValue("linux-amd64"), amd64, pinned)
        val absent = dir.resolve("release/absent.tar.gz")
        pin("missing", "linux-amd64", TARGETS.getValue("linux-amd64"), absent, "1".repeat(64))
        val own = mapOf(
            "linuxIntel" to "linux-amd64",
            "linuxArm" to "linux-aarch64",
            "macArm" to "darwin-aarch64",
            "windowsIntel" to "windows-amd64",
        )
        val machines = own.keys + "macIntel" + "macIntelRelease"
        val refused = listOf("wrongHost", "changedArchive", "missingArchive")
        val scratch = ScratchBuild(dir, NativeCodeModeHost::class.java, SCRIPT)

        val build = scratch.run(machines + refused)

        val hosts = TARGETS.keys.associateWith { "host of $it" }
        val expected = own.mapValues { (_, platform) -> hosts.filterKeys { it == platform } } +
            mapOf("macIntel" to emptyMap<String, String>(), "macIntelRelease" to hosts)
        assertEquals(expected, machines.associateWith(::staged), build.output)
        assertTrue(Files.exists(dir.resolve("build/macIntel/splice/codemode/native/platforms")), build.output)
        assertEquals(1, build.status, build.output)
        val refusals = listOf(
            "The native host for linux-amd64 is built for $MAC_TARGET, not x86_64-unknown-linux-musl",
            "Checksum mismatch for linux-amd64.tar.gz from ${amd64.toUri()}: expected $pinned, got $published",
            "Downloading absent.tar.gz from ${absent.toUri()}",
        )
        assertEquals(emptyList<String>(), refusals.filterNot { it in build.output }, build.output)
        assertEquals(refused.associateWith { emptyMap<String, String>() }, refused.associateWith(::staged))

        archives.values.forEach(Files::delete)
        dir.resolve("build").toFile().deleteRecursively()
        val again = scratch.run(listOf("macIntelRelease"))
        assertEquals(hosts, staged("macIntelRelease"), again.output)
    }
}
