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
        try {
            unpack(bundle.payload, target, bundle.sha256)
        } catch (error: IOException) {
            // Every later script tries again, so a partial copy left here would fill the space each retry needs.
            removeAtExit(listOf(target, temporary).filterNot { removed(it, error) })
            throw error
        }
        removeAtExit(listOf(target, temporary))
        directory = temporary
        executable = target
        return target
    }

    /** Whether [path] is gone. What kept it is told along with [failure], which stays the reason nothing was unpacked. */
    private fun removed(path: Path, failure: IOException): Boolean = try {
        Files.deleteIfExists(path)
        true
    } catch (error: IOException) {
        failure.addSuppressed(error)
        false
    }

    /** Oct 29, 2026: the daemon never reaches close(), so every restart left its unpacked host in /tmp (246 folders,
     *  12.6 GB, since Oct 24). The JVM removes [paths] at exit, a normal one or SIGTERM, in reverse order of
     *  registration, so what is inside a folder comes before the folder here and is registered after it. A JVM killed
     *  outright still leaves them, and a path stays registered for the JVM's life, so only one left on disk is. */
    private fun removeAtExit(paths: List<Path>) {
        paths.asReversed().forEach { it.toFile().deleteOnExit() }
    }

    private fun unpack(source: URL, target: Path, expected: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        // The gzip header is read while GZIPInputStream is built, so the stream under it is closed on its own.
        source.openStream().use { resource ->
            java.security.DigestInputStream(GZIPInputStream(resource), digest).use { verified ->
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
