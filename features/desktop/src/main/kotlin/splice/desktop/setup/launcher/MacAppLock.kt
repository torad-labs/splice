// Advisory lock for macOS Applications root transactions and effective-UID OS account-home lookup.
package splice.desktop.setup.launcher

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStderr
import java.io.IOException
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
    private val accountHomeByUid = ConcurrentHashMap<String, Optional<Path>>()

    /** Acquires an in-JVM mutex and an OS advisory lock inside [appsRoot] to serialize bundle creation, owner
     *  registration, script refresh, and last-owner retirement across threads and processes. */
    public fun acquire(appsRoot: Path): AutoCloseable {
        if (!Files.isDirectory(appsRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("refusing to lock non-directory Applications root $appsRoot")
        }
        val realRoot = appsRoot.toRealPath()
        val mutex = inProcess.computeIfAbsent(realRoot) { ReentrantLock() }
        mutex.lock()
        return openFileLock(realRoot, mutex)
    }

    /** Resolves the invoking account's real OS home directory keyed strictly by effective OS UID (independent of
     *  `$HOME`, `-Duser.home`, `System.setProperty`, and JVM `user.name`), returning null when it cannot be verified
     *  so callers fail closed to private `~/Applications`. */
    public fun resolveOsAccountHome(osName: String): Path? {
        if (!osName.startsWith("Mac", ignoreCase = true) || !Files.isExecutable(Path.of(ID_BIN))) return null
        val uid = runCommand(ID_BIN, "-u")?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        return accountHomeByUid.computeIfAbsent(uid) { Optional.ofNullable(lookupAccountHomeForUid(it)) }.orElse(null)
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

    private fun lookupAccountHomeForUid(uid: String): Path? {
        val fromPwUid = if (Files.isExecutable(Path.of(PERL_BIN))) {
            runCommand(PERL_BIN, "-e", PERL_GETPWUID_SCRIPT)
                ?.lineSequence()
                ?.firstOrNull()
                ?.takeIf { it.startsWith("$uid:") }
                ?.removePrefix("$uid:")
                ?.takeIf(String::isNotBlank)
                ?.let(Path::of)
                ?.takeIf(Path::isAbsolute)
        } else {
            null
        }
        return fromPwUid ?: lookupMacDsclHomeForUid(uid)
    }

    private fun lookupMacDsclHomeForUid(uid: String): Path? {
        val account = if (Files.isExecutable(Path.of(DSCL_BIN))) {
            runCommand(ID_BIN, "-un")?.trim()?.takeIf(String::isNotBlank)
        } else {
            null
        }
        val output = account?.let {
            runCommand(DSCL_BIN, ".", "-read", "/Users/$it", "UniqueID", "NFSHomeDirectory")
        }
        val matchedUid = output != null && extractDsclField(output, DSCL_UID_PREFIX) == uid
        val rawHome = if (matchedUid) extractDsclField(output, DSCL_HOME_PREFIX) else null
        return rawHome?.let(Path::of)?.takeIf(Path::isAbsolute)
    }

    /** Parses both single-line (`NFSHomeDirectory: /Users/alice`) and multiline (`NFSHomeDirectory:\n /Users/A B`)
     *  `dscl -read` output formats. */
    private fun extractDsclField(output: String, prefix: String): String? {
        val lines = output.lines()
        for ((index, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (!trimmed.startsWith(prefix)) continue
            val inline = trimmed.removePrefix(prefix).trim()
            if (inline.isNotEmpty()) return inline
            return lines.getOrNull(index + 1)?.trim()?.takeIf(String::isNotBlank)
        }
        return null
    }

    private fun runCommand(vararg args: String): String? = Cancellables.runCatchingBestEffort {
        val request = ProcessRequest(
            args.toList(),
            TimeUnit.SECONDS.toMillis(OS_HOME_TIMEOUT_SECONDS),
            stderr = ProcessStderr.MERGE_INTO_STDOUT,
        )
        ProcessRunner().run(request).exitOrThrow()?.takeIf { it.code == 0 }?.stdout
    }.onFailure { HandledFailures.record("desktop.launchers.os_home_cmd", it) }.getOrNull()
}

private const val APPS_LOCK_FILE = ".splice-claude-app.lock"
private const val ID_BIN = "/usr/bin/id"
private const val PERL_BIN = "/usr/bin/perl"
private const val DSCL_BIN = "/usr/bin/dscl"
private const val PERL_GETPWUID_SCRIPT = "my \$u = \$>; my \$h = (getpwuid(\$u))[7]; print \"\$u:\$h\" if defined \$h;"
private const val DSCL_UID_PREFIX = "UniqueID:"
private const val DSCL_HOME_PREFIX = "NFSHomeDirectory:"

// why: getpwuid/dscl read local directory services in milliseconds; 2s bounds a wedged daemon to fail closed private.
private const val OS_HOME_TIMEOUT_SECONDS = 2L
private val LOCK_GROUP_PERMS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_WRITE,
)
