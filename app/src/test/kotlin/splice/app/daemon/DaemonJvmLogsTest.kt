package splice.app.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.storage.config.StatePaths
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import javax.management.ObjectName
import javax.management.openmbean.CompositeData

/** What a person finds after an out-of-memory daemon, or a GC they want to read: the dump in the state folder and the
 *  log in the logs folder the daemon itself resolved, wherever that is, with no help from the launcher. */
class DaemonJvmLogsTest {
    private val server = ManagementFactory.getPlatformMBeanServer()
    private val diagnostic = ObjectName(HOTSPOT_DIAGNOSTIC)

    private fun dumpPath(): String {
        val option = server.invoke(diagnostic, "getVMOption", arrayOf("HeapDumpPath"), arrayOf(STRING_TYPE))
        return (option as CompositeData).get("value").toString()
    }

    private fun setDumpPath(value: String) {
        server.invoke(diagnostic, "setVMOption", arrayOf("HeapDumpPath", value), arrayOf(STRING_TYPE, STRING_TYPE))
    }

    @Test
    fun `the heap dump path and the GC log follow the state the daemon resolved, spaces and quotes included`(
        @TempDir root: Path,
    ) {
        val home = Files.createDirectories(root.resolve("a home with 'spaces' and \$signs"))
        val paths = StatePaths(envReader = EnvReader { null }, homeDir = home)
        Files.createDirectories(paths.stateDir)
        Files.createDirectories(paths.logsDir)
        val log = paths.logsDir.resolve("gc.log")
        val before = dumpPath()
        val said = mutableListOf<String>()
        try {
            DaemonJvmLogs { said.add(it) }.apply(paths)
            assertEquals(paths.stateDir.resolve("splice-oom.hprof").toString(), dumpPath())
            // HotSpot opens the file synchronously. Check the active destination without forcing a GC.
            assertTrue(Files.isRegularFile(log), "no GC log at $log; the daemon said: $said")
            val active = server.invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"),
                "vmLog",
                arrayOf<Any>(arrayOf("list")),
                arrayOf("[Ljava.lang.String;"),
            ).toString()
            assertTrue(active.lineSequence().any { log.toString() in it && "gc=info" in it }, active)
            assertEquals(emptyList<String>(), said)
        } finally {
            setDumpPath(before)
            // Takes this test's output out of the shared JVM's logging: no selection left, so the output goes.
            server.invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"),
                "vmLog",
                arrayOf<Any>(arrayOf("output=\"$log\"", "what=all=off")),
                arrayOf("[Ljava.lang.String;"),
            )
        }
    }

    @Test
    fun `a path the JVM would read as syntax is said, never written to a guessed folder`(@TempDir root: Path) {
        val home = Files.createDirectories(root.resolve("100%done"))
        val paths = StatePaths(envReader = EnvReader { null }, homeDir = home)
        val before = dumpPath()
        val said = mutableListOf<String>()
        try {
            DaemonJvmLogs { said.add(it) }.apply(paths)
            assertTrue(said.any { it.startsWith("gc log: not written") && "100%done" in it }, said.toString())
            assertTrue(Files.notExists(paths.logsDir.resolve("gc.log")))
        } finally {
            setDumpPath(before)
        }
    }
}
