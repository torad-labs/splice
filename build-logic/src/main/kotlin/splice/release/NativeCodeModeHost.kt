package splice.release

import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import java.util.zip.GZIPOutputStream
import javax.inject.Inject

private const val CONNECT_TIMEOUT_MS = 30_000
private const val STALL_TIMEOUT_MS = 120_000

/** Packages only checksum-qualified native hosts, each taken from the release archive its `host.properties` pins. An
 *  archive is downloaded once per machine into [cache], so later builds need no network. A missing supported target,
 *  a failed download or a wrong checksum is a build failure. */
abstract class NativeCodeModeHost @Inject constructor(private val archives: ArchiveOperations) : DefaultTask() {
    @get:InputDirectory
    abstract val artifacts: DirectoryProperty

    @get:Input
    abstract val platforms: ListProperty<String>

    /** The downloaded archives, each named by its SHA-256 and shared by every checkout on this machine. */
    @get:Internal
    abstract val cache: DirectoryProperty

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @TaskAction
    fun stage() {
        val source = artifacts.get().asFile
        val output = destination.get().asFile
        output.deleteRecursively()
        platforms.get().forEach { platform ->
            val manifest = source.resolve(platform).resolve("host.properties")
            check(manifest.isFile) {
                "Missing pinned native code-mode host for $platform; add its host.properties before packaging"
            }
            val target = output.resolve("splice/codemode/native/$platform")
            pack(platform, pin(platform, manifest), target.resolve("codex-code-mode-host.gz"))
            manifest.copyTo(target.resolve(manifest.name))
        }
        // Every platform the tree pins a host for, packaged here or not. A build that lacks this machine's host reads
        // it to tell a build made for another machine (one is pinned, this build left it out) from a machine no host
        // exists for (an Intel Mac), so `splice doctor` and the installer name a fix only where there is one.
        val pinned = source.listFiles { directory -> directory.resolve("host.properties").isFile }.orEmpty()
            .map(File::getName).sorted()
        val index = output.resolve("splice/codemode/native/platforms")
        index.parentFile.mkdirs()
        index.writeText(pinned.joinToString("\n", postfix = "\n"))
        val license = output.resolve("META-INF/licenses/codex-code-mode-host/LICENSE")
        license.parentFile.mkdirs()
        source.resolve("LICENSE").copyTo(license)
    }

    private fun pin(platform: String, manifest: File): Properties {
        val metadata = Properties().apply { manifest.inputStream().use(::load) }
        check(metadata.getProperty("protocolVersion") == "1") { "Unsupported native host protocol" }
        val target = metadata.getProperty("target")
        val expected = IsolatePlatforms.targets.getValue(platform)
        check(target == expected) { "The native host for $platform is built for $target, not $expected" }
        return metadata
    }

    /** Writes the executable in [pin]'s release archive to [payload], gzipped, once both checksums match. */
    private fun pack(platform: String, pin: Properties, payload: File) {
        val origin = pin.getProperty("origin")
        val archive = archive(origin, pin.getProperty("archiveSha256"))
        val executable = archives.tarTree(archives.gzip(archive)).singleFile
        val actual = sha256(executable)
        check(actual == pin.getProperty("sha256")) {
            "Native host SHA-256 mismatch for $platform: ${executable.name} in $archive from $origin is $actual, " +
                "host.properties pins ${pin.getProperty("sha256")}"
        }
        payload.parentFile.mkdirs()
        GZIPOutputStream(payload.outputStream()).use { output -> executable.inputStream().use { it.copyTo(output) } }
    }

    private fun archive(origin: String, expected: String): File {
        val file = cache.get().asFile.resolve("$expected.tar.gz")
        if (file.isFile) return file
        file.parentFile.mkdirs()
        val partial = File.createTempFile(expected, ".part", file.parentFile)
        try {
            download(origin, partial)
            val actual = sha256(partial)
            check(actual == expected) {
                "Checksum mismatch for ${origin.substringAfterLast('/')} from $origin: " +
                    "expected $expected, got $actual"
            }
            Files.move(partial.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally {
            partial.delete()
        }
        return file
    }

    private fun download(origin: String, into: File) {
        // Printed even by a quiet build: a failed connection's own error does not always name the address.
        logger.quiet("Downloading ${origin.substringAfterLast('/')} from $origin")
        val connection = URI(origin).toURL().openConnection()
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = STALL_TIMEOUT_MS
        connection.getInputStream().use { input -> into.outputStream().use(input::copyTo) }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            generateSequence { input.read(buffer).takeIf { it >= 0 } }.forEach { digest.update(buffer, 0, it) }
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
