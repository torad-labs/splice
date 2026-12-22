// NEW: the worker class's owning archive, not an install pathname or a launcher/pathing jar.
package splice.codemode

import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.storage.config.StatePaths
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile
import java.util.zip.ZipException

/** Process-wide pins are captured synchronously before prewarm and reused across runtime replacements. */
public object WorkerArtifacts {
    private val archive = WorkerArchive(
        "splice/codemode/NativeCodeModeRuntime.class",
        WorkerArchiveStamp.entries(),
        WorkerArchiveStamp.fingerprint(),
    )

    public fun selectProcessState(stateDir: Path): Unit = archive.selectProcessState(stateDir)

    public fun pinAtBoot(): Unit = archive.pinAtBoot()
}

/** The native runtime and qualification worker pin the archive that owns their own compiled classes. */
internal class WorkerArchive(
    private val resourceName: String,
    private val entries: Array<String>,
    private val loaded: String,
) {
    // why: a pin lives as long as this process, so it is kept in the process's own state folder. A daemon a test boots
    // inside a home it lends the process pinned there, the test deleted the home when it ended, and every later worker
    // in that JVM started from a jar that was gone (Oct 26, 2026).
    private val daemonState = AtomicReference<Path>()
    private val pins by lazy {
        WorkerArtifactPins(daemonState.get() ?: StatePaths(homeDir = UserHome.processDir()).stateDir)
    }
    private val running by lazy {
        val resource = ClassLoader.getSystemResource(resourceName)
        if (resource?.protocol == "jar") {
            val archive = Path.of(URI.create(resource.path.substringBefore("!/")))
            val dependencies = System.getProperty("java.class.path").split(File.pathSeparator)
                .filterNot { Path.of(it).toAbsolutePath().normalize() == archive.toAbsolutePath().normalize() }
            (listOf(verifiedArchive(archive).toString()) + dependencies).joinToString(File.pathSeparator)
        } else {
            System.getProperty("java.class.path")
        }
    }

    /** Only a process boot owns its state for the JVM lifetime. Embedded daemons can borrow temporary homes. */
    public fun selectProcessState(stateDir: Path) {
        val _ = daemonState.compareAndSet(null, stateDir)
    }

    /** Capture before daemon heads start, rather than when their first script constructs a runtime. */
    public fun pinAtBoot() {
        check(runningClasspath().isNotBlank()) { "Worker archive classpath is required" }
    }

    internal fun runningClasspath(): String = running

    /** Development directories stay intact; explicit archive fixtures pin the archive owning the worker. */
    internal fun pinClasspath(classpath: String): String =
        classpath.split(File.pathSeparator).joinToString(File.pathSeparator, transform = ::pinEntry)

    private fun pinEntry(entry: String): String {
        val path = Path.of(entry)
        if (!Files.isRegularFile(path)) return entry
        return if (ownsWorker(path)) pins.pin(path).toString() else entry
    }

    private fun ownsWorker(path: Path): Boolean = try {
        JarFile(path.toFile()).use { it.getJarEntry(resourceName) != null }
    } catch (failure: ZipException) {
        // Java ignores non-archive files on a classpath too, regardless of their filename suffix.
        HandledFailures.record("codemode.workerArtifacts.inspectJar", failure)
        false
    }

    private fun verifiedArchive(archive: Path): Path {
        val pinned = pins.pin(archive)
        val captured = JarFile(pinned.toFile()).use { jar ->
            val digest = MessageDigest.getInstance("SHA-256")
            for (name in entries) {
                val entry = jar.getJarEntry(name)
                    ?: throw IOException("The jar at $archive lost $name before code mode pinned it; restart splice")
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                jar.getInputStream(entry).use { digest.update(it.readBytes()) }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        if (loaded != captured) {
            throw IOException("The jar at $archive was replaced before code mode pinned it; restart splice")
        }
        return pinned
    }
}
