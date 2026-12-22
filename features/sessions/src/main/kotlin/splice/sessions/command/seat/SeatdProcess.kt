// NEW: injectable subprocess execution seam for `seatd` and direct launch fallbacks.
package splice.sessions.command.seat

import splice.core.util.SafeFailureText
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool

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

/** Runs `seatd` subprocesses, draining stdout and stderr concurrently so large captures never stall. */
internal class ProcessSeatdRunner(
    private val drains: Executor = ForkJoinPool.commonPool(),
) : SeatdRunner {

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
        val process = builder.start()
        if (inheritIo) {
            SeatdCommandResult(process.waitFor(), "", "")
        } else {
            process.outputStream.close()
            val out = CompletableFuture.supplyAsync({ process.inputStream.bufferedReader().readText() }, drains)
            val err = CompletableFuture.supplyAsync({ process.errorStream.bufferedReader().readText() }, drains)
            val code = process.waitFor()
            SeatdCommandResult(code, out.get(), err.get())
        }
    } catch (e: IOException) {
        SeatdCommandResult(SEATD_EXEC_FAILED, "", SafeFailureText.render(e))
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        SeatdCommandResult(SEATD_EXEC_FAILED, "", SafeFailureText.render(e))
    }
}
