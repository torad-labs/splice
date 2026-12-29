// Process-backed SeatdCommandRunner for invoking the local `seatd` CLI with bounded timeouts and output.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import splice.core.process.ProcessTree
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.install.SeatdOnMachine
import splice.storage.process.ProcessRunner
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// why: bound the stream reader wait after process exit so a leaked child descriptor cannot stall the caller.
private const val SEATD_STREAM_DRAIN_MS = 1_000L

// why: seatd bounds a capture to 128 KiB and lists a seat in some 400 bytes, so no answer of its comes near this.
private const val SEATD_OUTPUT_MAX_MIB = 8
private const val SEATD_OUTPUT_MAX_BYTES = SEATD_OUTPUT_MAX_MIB * 1024 * 1024

public data class SeatdExecResult(public val exitCode: Int, public val stdout: String, public val stderr: String)

public fun interface SeatdCommandRunner {
    public suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult
}

public class ProcessSeatdCommandRunner(
    private val env: EnvReader = EnvReader(System::getenv),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) : SeatdCommandRunner {
    override suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult = runInterruptible(io) {
        val binary = resolveBinary()
        val process = try {
            ProcessRunner().pipe(listOf(binary) + args, error = ProcessBuilder.Redirect.PIPE)
        } catch (failure: IOException) {
            HandledFailures.record("control.seatd_peer_process.start_binary", failure)
            return@runInterruptible SeatdExecResult(-1, "", "seatd binary not found")
        }
        exec(process, timeoutMs)
    }

    private fun resolveBinary(): String = SeatdOnMachine(env).find()?.seatd?.toString() ?: "seatd"

    private fun exec(process: Process, timeoutMs: Long): SeatdExecResult {
        val stdoutTask = FutureTask { captured(process, process.inputStream) }
        val stderrTask = FutureTask { captured(process, process.errorStream) }
        Thread.ofVirtual().start(stdoutTask)
        Thread.ofVirtual().start(stderrTask)
        return try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                ProcessTree(process).kill()
                SeatdExecResult(-1, "", "seatd timed out after ${timeoutMs}ms")
            } else {
                val stdout = readStream(stdoutTask)
                val stderr = readStream(stderrTask)
                if (stdout == null || stderr == null) {
                    SeatdExecResult(-1, "", "seatd printed more than $SEATD_OUTPUT_MAX_MIB MiB")
                } else {
                    SeatdExecResult(process.exitValue(), stdout, stderr)
                }
            }
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
            stdoutTask.cancel(true)
            stderrTask.cancel(true)
        }
    }

    /** All that [stream] held, or null when it held more than [SEATD_OUTPUT_MAX_BYTES]: [process] is then ended, since
     *  nobody reads the rest it would wait to write. */
    private fun captured(process: Process, stream: InputStream): String? = stream.use {
        val bytes = it.readNBytes(SEATD_OUTPUT_MAX_BYTES + 1)
        if (bytes.size > SEATD_OUTPUT_MAX_BYTES) {
            ProcessTree(process).kill()
            null
        } else {
            bytes.decodeToString()
        }
    }

    private fun readStream(task: FutureTask<String?>): String? = try {
        task.get(SEATD_STREAM_DRAIN_MS, TimeUnit.MILLISECONDS)
    } catch (failure: TimeoutException) {
        HandledFailures.record("control.seatd_peer_process.drain_stream", failure)
        ""
    }
}
