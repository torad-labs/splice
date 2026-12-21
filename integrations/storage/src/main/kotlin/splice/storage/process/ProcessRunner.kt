package splice.storage.process

import splice.core.process.ProcessTree
import splice.core.util.Cancellables
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

public enum class ProcessStdout { CAPTURE, DISCARD, INHERIT }

public enum class ProcessStderr { DISCARD, INHERIT, MERGE_INTO_STDOUT }

public enum class ProcessStdin { DEFAULT, INHERIT, CLOSE }

/** Environment changes are applied in order: isolate, remove, then overlay. */
public class ProcessContext(
    public val directory: Path? = null,
    public val environment: Map<String, String> = emptyMap(),
    public val unset: Collection<String> = emptyList(),
    public val inherit: Boolean = true,
) {
    internal fun applyTo(builder: ProcessBuilder) {
        directory?.let { builder.directory(it.toFile()) }
        val overlay = unset.isNotEmpty() || environment.isNotEmpty()
        if (!inherit || overlay) {
            val target = builder.environment()
            if (!inherit) target.clear()
            unset.forEach(target::remove)
            target.putAll(environment)
        }
    }
}

public data class ProcessRequest(
    public val command: List<String>,
    public val timeoutMs: Long,
    public val stdout: ProcessStdout = ProcessStdout.CAPTURE,
    public val stderr: ProcessStderr = ProcessStderr.DISCARD,
    public val stdin: ProcessStdin = ProcessStdin.DEFAULT,
    public val userManagerBus: Boolean = false,
    public val killProcessTree: Boolean = false,
    public val drainTimeoutMs: Long = timeoutMs,
    public val context: ProcessContext = ProcessContext(),
    public val captureBytes: Int? = null,
)

public data class SpawnRequest(
    public val command: List<String>,
    public val context: ProcessContext = ProcessContext(),
    public val output: ProcessBuilder.Redirect = ProcessBuilder.Redirect.DISCARD,
    public val error: ProcessBuilder.Redirect? = ProcessBuilder.Redirect.DISCARD,
    public val input: ProcessBuilder.Redirect? = null,
    public val userManagerBus: Boolean = false,
)

public sealed class ProcessOutcome {
    /** For callers whose existing failure boundary handles I/O; a timeout has no exit code. */
    public fun exitOrThrow(): Exited? = when (this) {
        is Exited -> this
        is TimedOut -> null
        is Failed -> throw cause
    }

    public data class Exited(public val code: Int, public val stdout: String) : ProcessOutcome()

    public data class TimedOut(public val cause: Throwable? = null) : ProcessOutcome()

    public data class Failed(public val cause: Throwable) : ProcessOutcome()
}

public class ProcessRunner {
    /** Run [request] with bounded wait and bounded stdout drain; never leaks a live child past its deadline. */
    public fun run(request: ProcessRequest): ProcessOutcome {
        val process = Cancellables.runCatchingCancellable {
            configureRun(request).start()
        }.getOrElse { failure ->
            return ProcessOutcome.Failed(failure)
        }
        return awaitAndDrain(process, request)
    }

    /** The names inherited by a child, without exposing the values to the caller. */
    public fun environmentNames(): Set<String> = ProcessBuilder().environment().keys.toSet()

    /** Owns a stand-in pid for exactly as long as the caller keeps the input pipe open. */
    public fun anchor(): Process = spawn(SpawnRequest(listOf("/bin/sh", "-c", "trap '' HUP; exec cat")))

    /** Uses the caller's terminal for all three streams. */
    public fun interactive(command: List<String>, context: ProcessContext = ProcessContext()): ProcessBuilder =
        prepare(SpawnRequest(command, context)).inheritIO()

    /** The caller owns the returned process, its streams, and its termination. */
    public fun spawn(request: SpawnRequest): Process = prepare(request).start()

    /** A child whose stdout is a protocol stream, not a captured command result. */
    public fun pipe(
        command: List<String>,
        context: ProcessContext = ProcessContext(),
        error: ProcessBuilder.Redirect? = ProcessBuilder.Redirect.DISCARD,
        input: ProcessBuilder.Redirect? = null,
    ): Process = spawn(SpawnRequest(command, context, ProcessBuilder.Redirect.PIPE, error, input))

    /** For a launcher which must finish its command using the child's resolved environment. */
    public fun prepare(request: SpawnRequest): ProcessBuilder {
        val builder = ProcessBuilder(request.command)
        request.context.applyTo(builder)
        if (request.userManagerBus) UserManagerBus().supply(builder)
        builder.redirectOutput(request.output)
        if (request.error == null) {
            builder.redirectErrorStream(true)
        } else {
            builder.redirectError(request.error)
        }
        request.input?.let(builder::redirectInput)
        return builder
    }

    private fun configureRun(request: ProcessRequest): ProcessBuilder = prepare(
        SpawnRequest(
            command = request.command,
            context = request.context,
            output = when (request.stdout) {
                ProcessStdout.CAPTURE -> ProcessBuilder.Redirect.PIPE
                ProcessStdout.DISCARD -> ProcessBuilder.Redirect.DISCARD
                ProcessStdout.INHERIT -> ProcessBuilder.Redirect.INHERIT
            },
            error = when (request.stderr) {
                ProcessStderr.DISCARD -> ProcessBuilder.Redirect.DISCARD
                ProcessStderr.INHERIT -> ProcessBuilder.Redirect.INHERIT
                ProcessStderr.MERGE_INTO_STDOUT -> null
            },
            input = ProcessBuilder.Redirect.INHERIT.takeIf { request.stdin == ProcessStdin.INHERIT },
            userManagerBus = request.userManagerBus,
        ),
    )

    private fun awaitAndDrain(process: Process, request: ProcessRequest): ProcessOutcome {
        val reader = startReader(process, request)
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
            reader?.cancel(true)
            terminate(process, request)
        }
    }

    private fun startReader(process: Process, request: ProcessRequest): FutureTask<String>? {
        if (request.stdout != ProcessStdout.CAPTURE) return null
        return FutureTask {
            process.inputStream.use { stream ->
                val bound = request.captureBytes
                val bytes = if (bound == null) stream.readBytes() else stream.readNBytes(bound + 1)
                if (bound != null && bytes.size > bound) throw IOException("process output exceeded bound")
                bytes.decodeToString()
            }
        }.also { Thread.ofVirtual().start(it) }
    }

    private fun terminate(process: Process, request: ProcessRequest) {
        if (!process.isAlive) return
        if (request.killProcessTree) ProcessTree(process).kill() else process.destroyForcibly()
        // destroyForcibly only sends the signal. Do not report a stopped probe while it is still alive.
        check(process.waitFor(request.drainTimeoutMs, TimeUnit.MILLISECONDS)) { "Child did not exit after termination" }
    }
}
