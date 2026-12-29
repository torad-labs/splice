// One child process run to its end or to a deadline, for the tests that drive the shell commands splice ships.
package splice.app

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** How a child ended: its exit code and what it printed. Where the caller merged them into [output], [errors] is
 *  empty. */
internal data class EndedChild(val exit: Int, val output: String, val errors: String)

/** Runs a child whose output goes to files, so one that keeps its output open can't hold the test past its
 *  deadline. */
internal object BoundedChild {
    /** Runs [builder] on [input], then an end of input, keeping what it prints in [dir], the test's own folder. A child
     *  still running after [within] is killed and reaped with whatever it started, and the test fails with what it had
     *  printed. */
    fun run(builder: ProcessBuilder, dir: Path, within: Duration, input: String = ""): EndedChild {
        val output = dir.resolve("bounded-child.out")
        val errors = Files.writeString(dir.resolve("bounded-child.err"), "")
        val process = builder.redirectOutput(output.toFile()).redirectError(errors.toFile()).start()
        process.outputStream.use { it.write(input.toByteArray()) }
        val ended = process.waitFor(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        if (!ended) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly().waitFor()
        }
        val said = Files.readString(output)
        val complained = Files.readString(errors)
        check(ended) { "${builder.command()} was still running after $within: $said$complained" }
        return EndedChild(process.exitValue(), said, complained)
    }
}
