package splice.storage.process

import splice.core.process.LinuxProcStat
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

public val linuxProcRoot: Path = Path.of("/proc")

private val socket = Regex("""socket:\[(\d+)]""")

public data class ProcessStat(
    public val state: Char,
    public val parent: Long,
    public val group: Long,
    public val startTicks: Long,
)

/** Read a fresh kernel view. No process data, especially argv or environment, is retained here. */
public class LinuxProc(private val root: Path = linuxProcRoot) {
    public val self: Path = root.resolve("self")

    public fun uid(): Long? = (Files.getAttribute(self, "unix:uid") as? Int)?.toLong()
    public fun process(pid: Long): Path = root.resolve(pid.toString())
    public fun cwd(pid: Long): Path = process(pid).resolve("cwd")
    public fun executable(pid: Long): Path = process(pid).resolve("exe")
    public fun bootId(): String = Files.readString(root.resolve("sys/kernel/random/boot_id")).trim()
    public fun unixSockets(pid: Long): List<String> = Files.readAllLines(process(pid).resolve("net/unix"))
    public fun network(table: String): Path = root.resolve("net").resolve(table)

    public fun environment(pid: Long): ByteArray = Files.readAllBytes(process(pid).resolve("environ"))
    public fun arguments(pid: Long): String = Files.readAllBytes(process(pid).resolve("cmdline")).decodeToString()
    public fun lines(pid: Long, file: String): List<String> = Files.readAllLines(process(pid).resolve(file))

    public fun pids(): List<Long> = Files.newDirectoryStream(root).use { entries ->
        entries.mapNotNull { it.fileName.toString().toLongOrNull() }
    }

    /** A disappearing PID is normal. Other read failures and malformed records must not imply a
     *  complete process table: the mod supervisor cannot assume an unreadable process group is dead. */
    public fun stat(pid: Long): ProcessStat? {
        val record = readStat(pid) ?: return null
        return ProcessStat(
            record.state ?: malformed(pid),
            record.parentPid ?: malformed(pid),
            record.processGroup ?: malformed(pid),
            record.startTicks ?: malformed(pid),
        )
    }

    /** A partial stat can still prove a parent link, never a complete identity. */
    public fun parent(pid: Long): Long? = readStat(pid)?.parentPid

    private fun readStat(pid: Long): LinuxProcStat? {
        val record = try {
            LinuxProcStat(Files.readAllBytes(process(pid).resolve("stat")))
        } catch (gone: NoSuchFileException) {
            HandledFailures.record("proc.stat.exited", gone)
            return null
        }
        if (record.pid != pid || record.state == null) malformed(pid)
        return record
    }

    private fun malformed(pid: Long): Nothing = throw IOException("malformed stat for PID $pid")

    /** Verify a whole-file JVM lock without opening the locked file. A descriptor, a pid or a pathname
     *  alone is not evidence: fdinfo must report this process holding the write lock on that inode. */
    public fun holdsWriteLock(pid: Long, file: Path): Boolean = try {
        val lock = Regex("""lock:\s+\d+:\s+POSIX\s+ADVISORY\s+WRITE\s+$pid\s+\S+\s+0\s+EOF""")
        val directory = process(pid)
        Files.newDirectoryStream(directory.resolve("fd")).use { descriptors ->
            descriptors.any { fd -> locks(fd, file, directory.resolve("fdinfo").resolve(fd.fileName), lock) }
        }
    } catch (failure: IOException) {
        HandledFailures.record("proc.lock_unavailable", failure)
        false
    } catch (failure: SecurityException) {
        HandledFailures.record("proc.lock_denied", failure)
        false
    }

    /** Whether [fd] is [file], held under [lock] by its [info]. One closed meanwhile holds nothing. */
    private fun locks(fd: Path, file: Path, info: Path, lock: Regex): Boolean = try {
        Files.isSameFile(fd, file) && Files.readAllLines(info).any(lock::matches) && Files.isSameFile(fd, file)
    } catch (closed: NoSuchFileException) {
        HandledFailures.record("proc.fd_closed", closed)
        false
    }

    public fun socketInodes(pid: Long): Set<String> =
        Files.newDirectoryStream(process(pid).resolve("fd")).use { descriptors ->
            descriptors.mapNotNull(::socketInode).toSet()
        }

    private fun socketInode(descriptor: Path): String? = try {
        socket.matchEntire(Files.readSymbolicLink(descriptor).toString())?.groupValues?.get(1)
    } catch (failure: IOException) {
        HandledFailures.record("proc.read_fd_io", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("proc.read_fd_security", failure)
        null
    }
}
