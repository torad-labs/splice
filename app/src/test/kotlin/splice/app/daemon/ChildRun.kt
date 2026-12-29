// NEW: one child JVM run to its end by a daemon test. Its output is read while it runs, so a full pipe never holds it,
// and it is given a bound, so a child that serves where it should have refused fails its test instead of holding it.
package splice.app.daemon

import java.util.concurrent.TimeUnit

private const val EXIT_BOUND_S = 60L
private const val DRAIN_S = 2L

/** How a child ended: [code] is null for one still running at its bound, which was then killed. */
internal data class ChildRun(val code: Int?, val output: String)

/** Runs [child] with its errors in its output, for at most [boundS] seconds. */
internal fun runToEnd(child: ProcessBuilder, boundS: Long = EXIT_BOUND_S): ChildRun {
    val process = child.redirectErrorStream(true).start()
    val output = StringBuffer()
    val reader = Thread { process.inputStream.bufferedReader().forEachLine { output.append(it).append('\n') } }
    reader.isDaemon = true
    reader.start()
    try {
        val exited = process.waitFor(boundS, TimeUnit.SECONDS)
        reader.join(TimeUnit.SECONDS.toMillis(DRAIN_S))
        return ChildRun(if (exited) process.exitValue() else null, output.toString())
    } finally {
        process.destroyForcibly()
    }
}
