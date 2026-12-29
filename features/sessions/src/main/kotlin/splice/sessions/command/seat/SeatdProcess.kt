// NEW: injectable subprocess execution seam for `seatd` and direct launch fallbacks.
package splice.sessions.command.seat

import splice.core.process.ProcessTree
import splice.core.util.SafeFailureText
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.FutureTask

// why: POSIX standard exit code for a command that could not be executed.
internal const val SEATD_EXEC_FAILED: Int = 127

internal data class SeatdInvocation(
    val binary: Path,
    val args: List<String>,
    val env: Map<String, String> = emptyMap(),
    val workDir: Path? = null,
    val inheritIo: Boolean = false,
)

internal data class SeatdCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

internal fun interface SeatdRunner {
    fun run(invocation: SeatdInvocation): SeatdCommandResult
}

/** Runs `seatd` subprocesses, draining stdout and stderr concurrently so large captures never stall. A run that is
 *  interrupted ends the process it started. */
internal class ProcessSeatdRunner : SeatdRunner {

    override fun run(invocation: SeatdInvocation): SeatdCommandResult {
        val command = listOf(invocation.binary.toString()) + invocation.args
        val context = ProcessContext(invocation.workDir, invocation.env)
        val builder = if (invocation.inheritIo) {
            ProcessRunner().interactive(command, context)
        } else {
            ProcessRunner().prepare(
                SpawnRequest(command, context, ProcessBuilder.Redirect.PIPE, ProcessBuilder.Redirect.PIPE),
            )
        }
        return execute(builder, invocation.inheritIo)
    }

    private fun execute(builder: ProcessBuilder, inheritIo: Boolean): SeatdCommandResult = try {
        finished(builder.start(), inheritIo)
    } catch (e: IOException) {
        SeatdCommandResult(SEATD_EXEC_FAILED, "", SafeFailureText.render(e))
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        SeatdCommandResult(SEATD_EXEC_FAILED, "", SafeFailureText.render(e))
    }

    private fun finished(process: Process, inheritIo: Boolean): SeatdCommandResult = try {
        if (inheritIo) {
            SeatdCommandResult(process.waitFor(), "", "")
        } else {
            process.outputStream.close()
            val out = drained(process.inputStream)
            val err = drained(process.errorStream)
            val code = process.waitFor()
            SeatdCommandResult(code, out.get(), err.get())
        }
    } finally {
        // Ending the process closes its pipes, which ends their readers.
        if (process.isAlive) ProcessTree(process).kill()
    }

    /** [stream] read whole on a thread of its own, so neither pipe waits on the other or on work elsewhere. */
    private fun drained(stream: InputStream): FutureTask<String> =
        FutureTask { stream.bufferedReader().readText() }.also { Thread.ofVirtual().start(it) }
}
