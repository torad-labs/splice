package splice.storage.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ProcessRunnerTest {
    private val runner = ProcessRunner()

    @Test
    fun `a pipe keeps stdin open and applies unsets before overlays`(@TempDir dir: Path) {
        val child = runner.pipe(
            listOf("/bin/sh", "-c", "read line; printf '%s' \"\$HOME|\$line|${'$'}{USER-unset}\""),
            ProcessContext(dir, mapOf("HOME" to "fixture"), unset = listOf("USER", "HOME")),
        )
        try {
            child.outputStream.bufferedWriter().use { it.write("answer\n") }
            assertTrue(child.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
            assertEquals("fixture|answer|unset", child.inputStream.bufferedReader().use { it.readText() })
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    @Test
    fun `an isolated capture merges stderr and preserves a nonzero exit`() {
        val result = runner.run(
            ProcessRequest(
                listOf("/bin/sh", "-c", "printf '%s' \"${'$'}{HOME-unset}\" >&2; exit 7"),
                timeoutMs = 5_000,
                context = ProcessContext(inherit = false),
                stderr = ProcessStderr.MERGE_INTO_STDOUT,
                stdin = ProcessStdin.CLOSE,
            ),
        )
        assertEquals(ProcessOutcome.Exited(7, "unset"), result)
    }

    @Test
    fun `a byte bound rejects rather than truncates output and a blocked read times out`() {
        val request = ProcessRequest(listOf("/bin/sh", "-c", "printf 1234"), timeoutMs = 5_000, captureBytes = 4)
        assertEquals(ProcessOutcome.Exited(0, "1234"), runner.run(request))
        val refused = runner.run(request.copy(command = listOf("/bin/sh", "-c", "printf 12345")))
        assertInstanceOf(IOException::class.java, (refused as ProcessOutcome.Failed).cause)
        val blocked = request.copy(command = listOf("/bin/sh", "-c", "read line"), timeoutMs = 250)
        assertInstanceOf(ProcessOutcome.TimedOut::class.java, runner.run(blocked))
    }
}
