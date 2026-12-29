// A Code tab session's program as the pipe stops it for a switch: the program and what it started, as real processes.
package splice.desktop.pipe

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class PipeLegTest {
    @Test
    fun `a helper that ignores the stop is ended though its program left with its own code`(@TempDir sessions: Path) {
        val process = ProcessBuilder("bash", "-c", PROGRAM).start()
        assertEquals("ready", process.inputReader().readLine())
        val helper = process.toHandle().children().toList().single()
        try {
            val code = runBlocking { PipeLeg(process, sessions).stop(GRACE_MS) }

            assertEquals(PROGRAM_CODE, code)
            helper.onExit().get(GONE_S, TimeUnit.SECONDS)
        } finally {
            helper.destroyForcibly()
            process.destroyForcibly()
        }
    }
}

private const val PROGRAM_CODE = 7

/** A program that leaves when asked to, and a helper of its that does not. */
private const val PROGRAM = "trap 'exit $PROGRAM_CODE' TERM; " +
    "bash -c 'trap \"\" TERM; echo ready; while :; do sleep 0.1; done' & while :; do wait; done"

private const val GRACE_MS = 500L
private const val GONE_S = 10L
