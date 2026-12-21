// NEW: shared bounded process execution and detached spawn seam for features/lifecycle (Wave 6-A),
// replacing ad-hoc ProcessBuilder boilerplate across start, units, upgrade, restart, and seatd.
package splice.lifecycle.process

import splice.core.process.ProcessTree
import splice.core.util.Cancellables
import splice.storage.process.UserManagerBus
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal enum class ProcessStdout { CAPTURE, DISCARD, INHERIT }

internal enum class ProcessStderr { DISCARD, INHERIT, MERGE_INTO_STDOUT }

internal enum class ProcessStdin { DEFAULT, INHERIT, CLOSE }

internal data class ProcessRequest(
    val command: List<String>,
    val timeoutMs: Long,
    val stdout: ProcessStdout = ProcessStdout.CAPTURE,
    val stderr: ProcessStderr = ProcessStderr.DISCARD,
    val stdin: ProcessStdin = ProcessStdin.DEFAULT,
    val userManagerBus: Boolean = false,
    val killProcessTree: Boolean = false,
    val drainTimeoutMs: Long = timeoutMs,
)

internal data class SpawnRequest(
    val command: List<String>,
    val directory: Path? = null,
    val environment: Map<String, String> = emptyMap(),
    val output: ProcessBuilder.Redirect = ProcessBuilder.Redirect.DISCARD,
    val error: ProcessBuilder.Redirect? = ProcessBuilder.Redirect.DISCARD,
    val input: ProcessBuilder.Redirect? = null,
    val userManagerBus: Boolean = false,
)

internal sealed class ProcessOutcome {
    data class Exited(val code: Int, val stdout: String) : ProcessOutcome()

    data class TimedOut(val cause: Throwable? = null) : ProcessOutcome()

    data class Failed(val cause: Throwable) : ProcessOutcome()
}

internal class ProcessRunner {
    /** Run [request] with bounded wait and bounded stdout drain; never leaks a live child past its deadline. */
    fun run(request: ProcessRequest): ProcessOutcome {
        val process = Cancellables.runCatchingCancellable {
            configureRun(request).start()
        }.getOrElse { failure ->
            return ProcessOutcome.Failed(failure)
        }
        return awaitAndDrain(process, request)
    }

    /** Start a detached process described by [request] without waiting for it to exit. */
    fun spawn(request: SpawnRequest): Process {
        val builder = ProcessBuilder(request.command)
        if (request.userManagerBus) UserManagerBus().supply(builder)
        request.directory?.let { builder.directory(it.toFile()) }
        if (request.environment.isNotEmpty()) builder.environment().putAll(request.environment)
        builder.redirectOutput(request.output)
        if (request.error == null) {
            builder.redirectErrorStream(true)
        } else {
            builder.redirectError(request.error)
        }
        request.input?.let(builder::redirectInput)
        return builder.start()
    }

    private fun configureRun(request: ProcessRequest): ProcessBuilder {
        val builder = ProcessBuilder(request.command)
        if (request.userManagerBus) UserManagerBus().supply(builder)
        when (request.stdout) {
            ProcessStdout.CAPTURE -> Unit
            ProcessStdout.DISCARD -> builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            ProcessStdout.INHERIT -> builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
        }
        when (request.stderr) {
            ProcessStderr.DISCARD -> builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            ProcessStderr.INHERIT -> builder.redirectError(ProcessBuilder.Redirect.INHERIT)
            ProcessStderr.MERGE_INTO_STDOUT -> builder.redirectErrorStream(true)
        }
        if (request.stdin == ProcessStdin.INHERIT) builder.redirectInput(ProcessBuilder.Redirect.INHERIT)
        return builder
    }

    private fun awaitAndDrain(process: Process, request: ProcessRequest): ProcessOutcome {
        val reader = startReader(process, request.stdout)
        return try {
            if (request.stdin == ProcessStdin.CLOSE) process.outputStream.close()
            if (!process.waitFor(request.timeoutMs, TimeUnit.MILLISECONDS)) {
                ProcessOutcome.TimedOut()
            } else {
                val output = reader?.get(request.drainTimeoutMs, TimeUnit.MILLISECONDS).orEmpty()
                ProcessOutcome.Exited(process.exitValue(), output)
            }
        } catch (failure: TimeoutException) {
            ProcessOutcome.TimedOut(failure)
        } catch (failure: ExecutionException) {
            ProcessOutcome.Failed(failure.cause ?: failure)
        } finally {
            terminate(process, request.killProcessTree)
            reader?.cancel(true)
        }
    }

    private fun startReader(process: Process, stdout: ProcessStdout): FutureTask<String>? {
        if (stdout != ProcessStdout.CAPTURE) return null
        return FutureTask { process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }
            .also { Thread.ofVirtual().start(it) }
    }

    private fun terminate(process: Process, killProcessTree: Boolean) {
        if (!process.isAlive) return
        if (killProcessTree) ProcessTree(process).kill() else process.destroyForcibly()
    }
}
