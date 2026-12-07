// Advisory lock for macOS Applications root transactions and independent OS account-home lookup.
package splice.app.desktop.setup.launcher

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal object MacAppLock {
    private val inProcess = ConcurrentHashMap<Path, ReentrantLock>()
    private val accountHomeCache = ConcurrentHashMap<String, Optional<Path>>()

    /** Acquires an in-JVM mutex and an OS advisory lock inside [appsRoot] to serialize bundle creation, owner
     *  registration, script refresh, and last-owner retirement across threads and processes. */
    fun acquire(appsRoot: Path): AutoCloseable {
        if (!Files.isDirectory(appsRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("refusing to lock non-directory Applications root $appsRoot")
        }
        val realRoot = appsRoot.toRealPath()
        val mutex = inProcess.computeIfAbsent(realRoot) { ReentrantLock() }
        mutex.lock()
        return openFileLock(realRoot, mutex)
    }

    /** Resolves the invoking account's real OS home directory independently of `$HOME` and `-Duser.home`, returning
     *  null when it cannot be verified so callers default to private `~/Applications`. */
    fun resolveOsAccountHome(osName: String, osUserName: String): Path? {
        val overridden = ManagementFactory.getRuntimeMXBean().inputArguments.any { it.startsWith("-Duser.home=") }
        if (!overridden) {
            return UserHome.processDir(EnvReader { null })
        }
        val canQueryMac = osName.startsWith("Mac", ignoreCase = true) &&
            osUserName.isNotBlank() &&
            Files.isExecutable(Path.of(DSCL_BIN))
        if (!canQueryMac) return null
        return accountHomeCache.computeIfAbsent(osUserName) { Optional.ofNullable(lookupMacDsclHome(it)) }.orElse(null)
    }

    private fun openFileLock(realRoot: Path, mutex: ReentrantLock): AutoCloseable {
        var channel: FileChannel? = null
        var fileLock: FileLock? = null
        var acquired = false
        try {
            val lockPath = realRoot.resolve(APPS_LOCK_FILE)
            if (Files.isSymbolicLink(lockPath)) throw IOException("refusing symlinked lock file $lockPath")
            channel = FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            applyGroupLockPerms(lockPath)
            fileLock = channel.lock()
            acquired = true
            val heldLock = fileLock
            val heldChannel = channel
            return AutoCloseable { release(heldLock, heldChannel, mutex) }
        } finally {
            if (!acquired) {
                closeQuietly(fileLock, channel)
                mutex.unlock()
            }
        }
    }

    private fun applyGroupLockPerms(lockPath: Path) {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return
        Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(lockPath, LOCK_GROUP_PERMS) }
            .onFailure { HandledFailures.record("desktop.launchers.lock_perms", it) }
    }

    private fun release(lock: FileLock, channel: FileChannel, mutex: ReentrantLock) {
        try {
            closeQuietly(lock, channel)
        } finally {
            mutex.unlock()
        }
    }

    private fun closeQuietly(lock: FileLock?, channel: FileChannel?) {
        Cancellables.runCatchingBestEffort { lock?.release() }
            .onFailure { HandledFailures.record("desktop.launchers.lock_release", it) }
        Cancellables.runCatchingBestEffort { channel?.close() }
            .onFailure { HandledFailures.record("desktop.launchers.lock_close", it) }
    }

    private fun lookupMacDsclHome(user: String): Path? = Cancellables.runCatchingBestEffort {
        val process = ProcessBuilder(DSCL_BIN, ".", "-read", "/Users/$user", "NFSHomeDirectory")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(DSCL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return@runCatchingBestEffort null
        }
        val text = process.inputStream.bufferedReader().readText()
        if (process.exitValue() != 0) return@runCatchingBestEffort null
        parseDsclHome(text)
    }.onFailure { HandledFailures.record("desktop.launchers.dscl_home", it) }.getOrNull()

    private fun parseDsclHome(output: String): Path? {
        val raw = output.lineSequence()
            .map(String::trim)
            .firstOrNull { it.startsWith(DSCL_HOME_PREFIX) }
            ?.removePrefix(DSCL_HOME_PREFIX)
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: return null
        return Path.of(raw).takeIf(Path::isAbsolute)
    }
}

private const val APPS_LOCK_FILE = ".splice-claude-app.lock"
private const val DSCL_BIN = "/usr/bin/dscl"
private const val DSCL_HOME_PREFIX = "NFSHomeDirectory:"

// why: dscl reads local Open Directory in milliseconds; 2s bounds a wedged daemon so we fall back to ~/Applications.
private const val DSCL_TIMEOUT_SECONDS = 2L
private val LOCK_GROUP_PERMS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_WRITE,
)
