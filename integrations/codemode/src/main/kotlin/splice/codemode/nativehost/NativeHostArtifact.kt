package splice.codemode.nativehost

import splice.upstream.codemode.availability.CodeModeAvailability
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

internal const val NATIVE_HOST_RELEASE: String = "0.179.0"
internal const val NATIVE_HOST_SOURCE_REVISION: String = "def35dcf1e9d26e96d542cbe87d9db15d088cb6b"

/** A verified bundled host, unpacked into a folder of its own under [parent]. It never searches PATH, a Codex
 *  installation, or a user-controlled cache. */
public class NativeHostArtifact(
    resources: ClassLoader? = Thread.currentThread().contextClassLoader,
    private val parent: Path = Path.of(System.getProperty("java.io.tmpdir")),
) : AutoCloseable {
    private val readiness = NativeHostReadiness(resources)
    private var directory: Path? = null
    private var executable: Path? = null

    /** Checks only the pinned platform manifest and payload presence, without unpacking or spawning a host. */
    public fun availability(): CodeModeAvailability = readiness.availability()

    /** For a report of an unavailable host: whether a build made for this machine would hold one. */
    public fun pinnedForThisMachine(): Boolean = readiness.pinnedForThisMachine()

    @Synchronized
    public fun resolve(): Path {
        executable?.let { return it }
        val bundle = readiness.bundle()
        val temporary = createDirectory()
        val name = if (bundle.platform.startsWith("windows")) "codex-code-mode-host.exe" else "codex-code-mode-host"
        val target = temporary.resolve(name)
        // Oct 29, 2026: the daemon never reaches close(), so every restart left its unpacked host in /tmp (246
        // folders, 12.6 GB, since Oct 24). The JVM removes both at exit, a normal one or SIGTERM, in reverse order of
        // registration: the host first, then its folder. A JVM killed outright still leaves them.
        temporary.toFile().deleteOnExit()
        target.toFile().deleteOnExit()
        try {
            unpack(bundle.payload, target, bundle.sha256)
        } catch (error: IOException) {
            // Every later script tries again, so a partial copy left here would fill the space each retry needs.
            Files.deleteIfExists(target)
            Files.delete(temporary)
            throw error
        }
        directory = temporary
        executable = target
        return target
    }

    private fun unpack(source: URL, target: Path, expected: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        val resource = source.openStream()
        GZIPInputStream(resource).use { input ->
            java.security.DigestInputStream(input, digest).use { verified ->
                Files.newOutputStream(target).use(verified::transferTo)
            }
        }
        val actual = java.util.HexFormat.of().formatHex(digest.digest())
        verifyExecutable(target, actual, expected)
    }

    private fun verifyExecutable(target: Path, actual: String, expected: String) {
        if (actual != expected) throw IOException("Bundled native host failed SHA-256 verification")
        if (!target.toFile().setExecutable(true, true)) throw IOException("Cannot make bundled native host executable")
    }

    private fun createDirectory(): Path = if (Files.getFileStore(parent).supportsFileAttributeView("posix")) {
        Files.createTempDirectory(
            parent,
            "splice-native-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
        )
    } else {
        Files.createTempDirectory(parent, "splice-native-")
    }

    @Synchronized
    override fun close() {
        executable?.let(Files::deleteIfExists)
        executable = null
        directory?.let { path ->
            Files.newDirectoryStream(path).use { children -> children.forEach(Files::deleteIfExists) }
            Files.deleteIfExists(path)
        }
        directory = null
    }
}
