package splice.storage.process

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

public val linuxProcRoot: Path = Path.of("/proc")

// Field 22 relative to field 3 (state), after the command's final closing parenthesis.
private const val START_TICKS = 19
private val spaces = Regex("""\s+""")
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
        val fields = statFields(pid) ?: return null
        return parse(fields) ?: throw IOException("malformed stat for PID $pid")
    }

    /** A process tree needs only the parent. It cannot use that partial record to prove process identity. */
    public fun parent(pid: Long): Long? = statFields(pid)?.getOrNull(1)?.toLongOrNull()

    private fun statFields(pid: Long): List<String>? {
        val text = try {
            Files.readString(process(pid).resolve("stat"), Charsets.ISO_8859_1)
        } catch (gone: NoSuchFileException) {
            HandledFailures.record("proc.stat.exited", gone)
            return null
        }
        val end = text.lastIndexOf(") ")
        if (!text.startsWith("$pid (") || end < 0) throw IOException("malformed stat for PID $pid")
        val fields = text.substring(end + 2).trimEnd().split(spaces)
        if (fields.first().length != 1) throw IOException("malformed state for PID $pid")
        return fields
    }

    private fun parse(fields: List<String>): ProcessStat? {
        val parent = fields.getOrNull(1)?.toLongOrNull() ?: return null
        val group = fields.getOrNull(2)?.toLongOrNull() ?: return null
        val start = fields.getOrNull(START_TICKS)?.toLongOrNull() ?: return null
        return ProcessStat(fields.first().single(), parent, group, start)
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
