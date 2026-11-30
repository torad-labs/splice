// NEW: shared-host transport owns process cleanup independently of individual script contexts.
package splice.codemode

import kotlinx.coroutines.CancellationException
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val CLOSE_WAIT_MS: Long = 250

internal fun interface WorkerExited {
    operator fun invoke()
}

internal fun interface CodeModeCleanup {
    operator fun invoke()
}

/** Owns the shared host's streams and observes exit even when stream cleanup fails. */
internal class WorkerChannel(
    private val process: Process,
    val input: DataInputStream = DataInputStream(process.inputStream.buffered()),
    val output: DataOutputStream = DataOutputStream(process.outputStream.buffered()),
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val exited = CompletableFuture<Unit>()

    init {
        process.onExit().thenRun { exited.complete(Unit) }
    }

    fun afterExit(action: WorkerExited) {
        exited.thenRun { action() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            var cancellation: CancellationException? = null
            cancellation = cleanup(cancellation, CodeModeCleanup(::destroyProcess))
            cancellation = cleanup(cancellation, CodeModeCleanup { closeStream(output) })
            cancellation = cleanup(cancellation, CodeModeCleanup { closeStream(input) })
            cancellation = cleanup(cancellation, CodeModeCleanup(::observeExitAfterWait))
            cancellation?.let { throw it }
        }
    }

    private fun cleanup(current: CancellationException?, action: CodeModeCleanup): CancellationException? = try {
        action()
        current
    } catch (error: CancellationException) {
        current ?: error
    }

    private fun destroyProcess() {
        // A failed destroy must not prevent cleanup of the remaining streams.
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { process.destroyForcibly() },
            "codemode.workerChannel.destroyProcess",
        )
    }

    private fun closeStream(stream: Closeable) {
        // Cleanup continues; the process exit observer is the lifetime evidence.
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { stream.close() },
            "codemode.workerChannel.closeStream",
        )
    }

    private fun observeExitAfterWait() {
        if (waitForExit()) exited.complete(Unit)
    }

    private fun waitForExit(): Boolean = Cancellables.runCatchingBestEffort {
        process.waitFor(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)
    }.getOrElse { failure ->
        // A failed wait is not evidence of exit; onExit retains ownership.
        HandledFailures.record("codemode.workerChannel.waitForExit", failure)
        false
    }
}
