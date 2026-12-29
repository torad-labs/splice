// One program a test runs to its end. Both of its streams are read while it runs, so a full pipe never holds it, and it
// is given a bound, so a program that hangs fails its test instead of holding it.
package splice.app.desktop

import org.junit.jupiter.api.Assertions.assertTrue
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private const val EXIT_BOUND_S = 120L
private const val DRAIN_BOUND_S = 10L

/** How a program ended: its exit [code], and what it wrote to each stream. */
internal data class FinishedChild(val code: Int, val out: String, val err: String)

/** Runs [child] to its end. One still running after [EXIT_BOUND_S] is killed and fails the test. */
internal fun runToEnd(child: ProcessBuilder): FinishedChild {
    val process = child.start()
    try {
        val out = drained(process.inputStream)
        val err = drained(process.errorStream)
        val ended = process.waitFor(EXIT_BOUND_S, TimeUnit.SECONDS)
        if (!ended) process.destroyForcibly()
        val ran = FinishedChild(
            process.waitFor(),
            out.get(DRAIN_BOUND_S, TimeUnit.SECONDS),
            err.get(DRAIN_BOUND_S, TimeUnit.SECONDS),
        )
        assertTrue(ended, "still running after ${EXIT_BOUND_S}s, so it was killed: $ran")
        return ran
    } finally {
        process.destroyForcibly()
    }
}

/** All of [stream], read on its own thread. */
private fun drained(stream: InputStream): FutureTask<String> {
    val read = FutureTask<String> { stream.use { it.readBytes().decodeToString() } }
    Thread(read).apply { isDaemon = true }.start()
    return read
}
