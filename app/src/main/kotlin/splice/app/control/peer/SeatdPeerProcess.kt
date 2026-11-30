// Process-backed SeatdCommandRunner for invoking the local `seatd` CLI with bounded timeouts.
package splice.app.control.peer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import splice.core.config.InstallPaths
import splice.core.process.ProcessTree
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// why: bound the stream reader wait after process exit so a leaked child descriptor cannot stall the caller.
private const val SEATD_STREAM_DRAIN_MS = 1_000L

internal data class SeatdExecResult(val exitCode: Int, val stdout: String, val stderr: String)

internal fun interface SeatdCommandRunner {
    suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult
}

internal class ProcessSeatdCommandRunner(
    private val env: EnvReader = EnvReader(System::getenv),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) : SeatdCommandRunner {
    override suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult = runInterruptible(io) {
        val binary = resolveBinary()
        val process = try {
            ProcessBuilder(listOf(binary) + args).start()
        } catch (failure: IOException) {
            HandledFailures.record("control.seatd_peer_process.start_binary", failure)
            return@runInterruptible SeatdExecResult(-1, "", "seatd binary not found")
        }
        exec(process, timeoutMs)
    }

    private fun resolveBinary(): String {
        val paths = InstallPaths(envReader = env)
        val candidates = listOfNotNull(
            paths.binDir.resolve("seatd"),
            paths.desktopPipe?.resolveSibling("seatd"),
            Path.of("/usr/local/bin/seatd"),
            Path.of("/opt/homebrew/bin/seatd"),
        )
        return candidates.firstOrNull { Files.isExecutable(it) }?.toString() ?: "seatd"
    }

    private fun exec(process: Process, timeoutMs: Long): SeatdExecResult {
        val stdoutTask = FutureTask { process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
        val stderrTask = FutureTask { process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
        Thread.ofVirtual().start(stdoutTask)
        Thread.ofVirtual().start(stderrTask)
        return try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                ProcessTree(process).kill()
                SeatdExecResult(-1, "", "seatd timed out after ${timeoutMs}ms")
            } else {
                SeatdExecResult(process.exitValue(), readStream(stdoutTask), readStream(stderrTask))
            }
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
            stdoutTask.cancel(true)
            stderrTask.cancel(true)
        }
    }

    private fun readStream(task: FutureTask<String>): String = try {
        task.get(SEATD_STREAM_DRAIN_MS, TimeUnit.MILLISECONDS)
    } catch (failure: TimeoutException) {
        HandledFailures.record("control.seatd_peer_process.drain_stream", failure)
        ""
    }
}
