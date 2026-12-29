// NEW: one run of a gatherer (docs/specs/harness.md, decision 9), as a real process: what it reads and what it writes.
package splice.harness.workers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class GathererRunTest(@param:TempDir private val folder: Path) {
    @Test
    fun `a gatherer that writes more than a pipe holds before it reads its input still ends with its result`() =
        runBlocking {
            val command = GathererCommand(
                argv = listOf("bash", "-c", WRITES_THEN_READS),
                env = emptyMap(),
                unset = emptyList(),
                folder = folder,
                input = "x".repeat(PAST_A_PIPE),
            )

            val end = GathererRun(Dispatchers.IO).run(command, LIMIT_S) { }

            assertEquals(WorkerEnd.Result("read $PAST_A_PIPE"), end)
        }
}

/** More bytes than a pipe holds (64 KiB on Linux) while nothing reads it. */
private const val PAST_A_PIPE = 200_000

/** Fills its output before it reads a byte, then says how many bytes it was given. */
private const val WRITES_THEN_READS =
    "head -c $PAST_A_PIPE /dev/zero | tr '\\0' ' '; echo; " +
        "printf '{\"type\":\"result\",\"result\":\"read %d\"}\\n' \"$(wc -c)\""

private const val LIMIT_S = 5
