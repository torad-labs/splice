package splice.app.process

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal val linuxProcRoot: Path = Path.of("/proc")

// Field 22 relative to field 3 (state), after the command's final closing parenthesis.
private const val START_TICKS = 19
private val spaces = Regex("""\s+""")
private val socket = Regex("""socket:\[(\d+)]""")

internal data class ProcessStat(val state: Char, val parent: Long, val group: Long, val startTicks: Long)

/** Read a fresh kernel view. No process data, especially argv or environment, is retained here. */
internal class LinuxProc(private val root: Path = linuxProcRoot) {
    val self: Path = root.resolve("self")

    fun uid(): Long? = (Files.getAttribute(self, "unix:uid") as? Int)?.toLong()
    fun process(pid: Long): Path = root.resolve(pid.toString())
    fun cwd(pid: Long): Path = process(pid).resolve("cwd")
    fun executable(pid: Long): Path = process(pid).resolve("exe")
    fun bootId(): String = Files.readString(root.resolve("sys/kernel/random/boot_id")).trim()
    fun unixSockets(pid: Long): List<String> = Files.readAllLines(process(pid).resolve("net/unix"))
    fun network(table: String): Path = root.resolve("net").resolve(table)

    fun environment(pid: Long): ByteArray = Files.readAllBytes(process(pid).resolve("environ"))
    fun arguments(pid: Long): String = Files.readAllBytes(process(pid).resolve("cmdline")).decodeToString()
    fun lines(pid: Long, file: String): List<String> = Files.readAllLines(process(pid).resolve(file))

    fun pids(): List<Long> = Files.newDirectoryStream(root).use { entries ->
        entries.mapNotNull { it.fileName.toString().toLongOrNull() }
    }

    /** A disappearing PID is normal. Other read failures and malformed records must not imply a
     *  complete process table: the mod supervisor cannot assume an unreadable process group is dead. */
    fun stat(pid: Long): ProcessStat? {
        val text = try {
            Files.readString(process(pid).resolve("stat"), Charsets.ISO_8859_1)
        } catch (gone: NoSuchFileException) {
            HandledFailures.record("proc.stat.exited", gone)
            return null
        }
        return parse(pid, text) ?: throw IOException("malformed stat for PID $pid")
    }

    private fun parse(pid: Long, text: String): ProcessStat? {
        val end = text.lastIndexOf(") ")
        if (!text.startsWith("$pid (") || end < 0) return null
        val fields = text.substring(end + 2).trimEnd().split(spaces)
        val state = fields.first().singleOrNull() ?: return null
        val parent = fields.getOrNull(1)?.toLongOrNull() ?: return null
        val group = fields.getOrNull(2)?.toLongOrNull() ?: return null
        return fields.getOrNull(START_TICKS)?.toLongOrNull()?.let { ProcessStat(state, parent, group, it) }
    }

    fun socketInodes(pid: Long): Set<String> =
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
