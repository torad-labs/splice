package splice.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.console.DrainingRestartAdapter
import splice.core.util.EnvReader
import splice.core.util.INVOCATION_ID

class DrainingRestartSupervisionTest {

    @Test
    fun `the supervision probe answers from INVOCATION_ID and both ways`() {
        // The rig running this test was started by Gradle, not by a systemd unit, so the uninjected
        // read would pin whatever started the JVM and the supervised arm would be untestable. Both
        // arms are answered directly instead.
        assertTrue(
            DrainingRestartAdapter(EnvReader { if (it == INVOCATION_ID) "8c82ca38" else null })(),
            "a process systemd started is supervised — that is what INVOCATION_ID means",
        )
        assertTrue(
            !DrainingRestartAdapter(EnvReader { null })(),
            "a hand-started daemon is supervised by nothing, and the route must refuse it",
        )
        assertTrue(
            !DrainingRestartAdapter(EnvReader { if (it == INVOCATION_ID) "  " else null })(),
            "a blank value is not evidence of systemd: presence must be a real value, not an empty one",
        )
    }

    /** A foreground daemon in a desktop terminal inherits both variables from the terminal's unit. */
    @Test
    fun `only the process systemd started, or the daemon its launcher runs, is supervised`() {
        val own = ProcessHandle.current().pid()
        val parent = ProcessHandle.current().parent().orElseThrow().pid()
        val launched = mapOf("SPLICE_GENERATIONS" to "shim-1")

        assertTrue(supervised(startedByUnit = own), "the unit's own process is supervised")
        assertTrue(supervised(startedByUnit = parent, launched), "the launcher is the unit's process")
        assertFalse(supervised(startedByUnit = parent), "a shell's inherited value names another process")
        assertFalse(supervised(startedByUnit = own, launched), "under a launcher the unit's process is its parent")
    }

    private fun supervised(startedByUnit: Long, more: Map<String, String> = emptyMap()): Boolean {
        val vars = more + mapOf(INVOCATION_ID to "8c82ca38", "SYSTEMD_EXEC_PID" to startedByUnit.toString())
        return DrainingRestartAdapter(EnvReader(vars::get))()
    }
}
