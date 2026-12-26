// NEW: terminal detection for a process's own file descriptors (split from HarnessHook.kt so HarnessHook stays focused
// on hook payload reading and exit-code policy).
package splice.sessions.command.hook

import splice.core.util.HandledFailures
import splice.storage.process.LinuxProc
import java.io.IOException
import java.nio.file.Files

/** Whether one of this process's streams is a terminal. A hook's stdin is a pipe, so this is how a command tells a
 *  hook from an operator without also treating a piped stdout as one (System.console() is null then, and reading a real
 *  terminal would wait until the operator typed Ctrl-D); and how `splice desktop credential` tells the program that runs
 *  it from a person, and `splice desktop on` a person it can ask from a script. */
public fun interface StreamTerminal {
    public fun isTerminal(): Boolean
}

/** The file descriptors of stdin and stdout, as POSIX numbers them for every process. */
internal const val STDIN_FD = 0

// why: POSIX numbers a process's standard output 1, as it numbers its standard input 0.
public const val STDOUT_FD: Int = 1

/** `/proc/self/fd/<n>` names a terminal; anything else, including a pipe, does not. */
internal object StdinKind {
    fun terminal(link: String): Boolean = link.startsWith("/dev/pts/") || link.startsWith("/dev/tty")
}

/** The production [StreamTerminal], for file descriptor [fd] (stdin by default). When the kernel will not say, a
 *  missing console is not a terminal: a hook has no console, and treating it as one would skip the payload and exit 2. */
public class StreamDevice(fd: Int = STDIN_FD) : StreamTerminal {
    private val stream = LinuxProc().self.resolve("fd/$fd")

    override fun isTerminal(): Boolean {
        val link = if (!Files.isSymbolicLink(stream)) {
            null
        } else {
            try {
                Files.readSymbolicLink(stream).toString()
            } catch (failure: IOException) {
                HandledFailures.record("cli.stream_device.read_fd_link", failure)
                null
            } catch (failure: UnsupportedOperationException) {
                HandledFailures.record("cli.stream_device.read_fd_link", failure)
                null
            }
        }
        return if (link == null) System.console() != null else StdinKind.terminal(link)
    }
}
