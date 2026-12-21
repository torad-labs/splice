// Where the daemon JVM leaves its own records. The daemon points them at the state it resolved for itself, so the
// launcher starts one JVM and asks none where the state lives: a configuration the daemon refuses is refused by the
// daemon, with every finding listed, and the launcher passes only the flags that turn the records on.
package splice.app.daemon

import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.StatePaths
import java.lang.management.ManagementFactory
import java.nio.file.Path
import javax.management.JMException
import javax.management.JMRuntimeException
import javax.management.ObjectName

private const val DIAGNOSTIC_COMMANDS = "com.sun.management:type=DiagnosticCommand"
private const val STRING_ARRAY_TYPE = "[Ljava.lang.String;"
private const val DUMP_FILE = "splice-oom.hprof"
private const val GC_FILE = "gc.log"

/** The heap dump an out-of-memory daemon leaves, and the rolling GC log the profiler reads. Neither is a failure of
 *  boot when the JVM refuses it: a daemon that cannot record is still a daemon, and the refusal is in daemon.log. */
internal class DaemonJvmLogs(private val log: LogSink) {
    private val server = ManagementFactory.getPlatformMBeanServer()
    private val diagnostic = ObjectName(HOTSPOT_DIAGNOSTIC)
    private val commands = ObjectName(DIAGNOSTIC_COMMANDS)

    /** The dump goes to `<state>/splice-oom.hprof` and the GC log to `<logs>/gc.log`, five files of 20 MB with the
     *  time and uptime on each line. A dump path a person chose on the command line yields to the state folder, as it
     *  did when the launcher appended its own last. */
    fun apply(paths: StatePaths) {
        heapDump(paths.stateDir.resolve(DUMP_FILE))
        gcLog(paths.logsDir.resolve(GC_FILE))
    }

    private fun heapDump(file: Path) {
        try {
            val option = arrayOf("HeapDumpPath", file.toString())
            server.invoke(diagnostic, "setVMOption", option, arrayOf(STRING_TYPE, STRING_TYPE))
        } catch (error: JMException) {
            log("heap dump: not pointed at $file: ${SafeFailureText.render(error)}\n")
        } catch (error: JMRuntimeException) {
            log("heap dump: not pointed at $file: ${SafeFailureText.render(error)}\n")
        }
    }

    private fun gcLog(file: Path) {
        // The output name sits in double quotes so a space or an apostrophe in a home folder is data. A quote cannot
        // be carried that way, and a percent sign is a file-name pattern the JVM expands.
        val name = file.toString()
        if ('"' in name || '%' in name) {
            log("gc log: not written, the path holds a character the JVM reads as syntax: $name\n")
            return
        }
        val words = arrayOf(
            "output=\"$name\"",
            "output_options=filecount=5,filesize=20m",
            "what=gc",
            "decorators=time,uptime",
        )
        try {
            val said = server.invoke(commands, "vmLog", arrayOf<Any>(words), arrayOf(STRING_ARRAY_TYPE)) as? String
            if (!said.isNullOrBlank()) log("gc log: $name: ${said.trim()}\n")
        } catch (error: JMException) {
            log("gc log: not written to $name: ${SafeFailureText.render(error)}\n")
        } catch (error: JMRuntimeException) {
            log("gc log: not written to $name: ${SafeFailureText.render(error)}\n")
        }
    }
}
