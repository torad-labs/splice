package splice.desktop.steer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

private const val DEFAULT_WAKE_TIMEOUT_MS: Long = 120_000L
private const val OUTPUT_DRAIN_MS: Long = 1_000L

/** Outcome of one `splice-cowork wake` attempt for a Desktop project chat. */
public sealed class WakeOutcome {
    public data object Delivered : WakeOutcome()
    public data class Waiting(val reason: String) : WakeOutcome()
    public data class Archived(val reason: String) : WakeOutcome()
}

/** Receives live waiting reasons (such as `"screen locked"`) while `splice-cowork wake` runs. */
public fun interface WakeStatusListener {
    public suspend fun onWaiting(reason: String)
}

/** Runs `splice-cowork wake <peer> --id=<msgId>` for an idle, ended, or missed Desktop project chat. */
public fun interface CoworkWakeRunner {
    public suspend fun wake(peer: String, msgId: String, listener: WakeStatusListener): WakeOutcome
}

/**
 * Invokes the local `splice-cowork` executable while reading its output and enforcing the timeout concurrently,
 * so a hanging child process is always terminated and retried.
 */
public class ProcessCoworkWakeRunner(
    private val env: EnvReader,
    private val log: LogSink,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
    private val timeoutMs: Long = DEFAULT_WAKE_TIMEOUT_MS,
) : CoworkWakeRunner {
    override suspend fun wake(peer: String, msgId: String, listener: WakeStatusListener): WakeOutcome {
        val binary = resolveBinary() ?: return WakeOutcome.Waiting("splice-cowork not found")
        return withContext(io) {
            runWake(binary, peer, msgId, listener)
        }
    }

    private suspend fun runWake(
        binary: String,
        peer: String,
        msgId: String,
        listener: WakeStatusListener,
    ): WakeOutcome {
        val process = startProcess(binary, peer, msgId) ?: return WakeOutcome.Waiting("splice-cowork could not start")
        val lastLine = AtomicReference<String>()
        return coroutineScope {
            val reader = async(io) { drainOutput(process, lastLine, listener) }
            val exitCode = withTimeoutOrNull(timeoutMs) { runInterruptible(io) { process.waitFor() } }
            if (exitCode == null) {
                terminateStuck(process, reader, peer)
                val reason = lastLine.get()?.let(::normalizeReason) ?: "wake timed out"
                WakeOutcome.Waiting(reason)
            } else {
                withTimeoutOrNull(OUTPUT_DRAIN_MS) { reader.await() }
                reader.cancel()
                interpretExit(exitCode, lastLine.get().orEmpty(), peer)
            }
        }
    }

    private fun startProcess(binary: String, peer: String, msgId: String): Process? = try {
        ProcessBuilder(binary, "wake", peer, "--id=$msgId")
            .redirectErrorStream(true)
            .start()
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer_direct.wake_io", failure)
        log("[desktop-peer] splice-cowork wake could not start: ${SafeFailureText.render(failure)}\n")
        null
    }

    private suspend fun drainOutput(
        process: Process,
        lastLine: AtomicReference<String>,
        listener: WakeStatusListener,
    ) {
        Cancellables.runCatchingCancellable {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        lastLine.set(trimmed)
                        waitingNotice(trimmed)?.let { listener.onWaiting(it) }
                    }
                    line = reader.readLine()
                }
            }
        }
    }

    private fun terminateStuck(process: Process, reader: kotlinx.coroutines.Deferred<Unit>, peer: String) {
        process.toHandle().descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        Cancellables.runCatchingCancellable { process.inputStream.close() }
        reader.cancel()
        log("[desktop-peer] splice-cowork wake timed out for ${LogSafe.str(peer)}\n")
    }

    private fun interpretExit(exitCode: Int, detail: String, peer: String): WakeOutcome {
        if (exitCode == 0) return WakeOutcome.Delivered
        val reason = normalizeReason(detail).ifBlank { "wake failed (exit $exitCode)" }
        log("[desktop-peer] splice-cowork wake failed for ${LogSafe.str(peer)}: ${LogSafe.str(reason)}\n")
        return if (reason.contains("archived", ignoreCase = true)) {
            WakeOutcome.Archived(reason)
        } else {
            WakeOutcome.Waiting(reason)
        }
    }

    private fun waitingNotice(line: String): String? = when {
        line.contains("Screen is locked", ignoreCase = true) -> "screen locked"
        line.contains("person is typing", ignoreCase = true) -> "person is typing"
        line.contains("Desktop is in use", ignoreCase = true) -> "desktop is in use"
        else -> null
    }

    private fun normalizeReason(detail: String): String =
        waitingNotice(detail) ?: detail

    private fun resolveBinary(): String? {
        val explicit = env("SPLICE_COWORK_BIN")?.trim()?.takeIf(String::isNotEmpty)
        if (explicit != null && Files.isExecutable(Path.of(explicit))) return explicit
        val localBin = UserHome.dir(env).resolve(".local/bin/splice-cowork")
        if (Files.isExecutable(localBin)) return localBin.toString()
        val pathDirs = env("PATH").orEmpty().split(java.io.File.pathSeparatorChar).filter(String::isNotEmpty)
        return pathDirs.map { Path.of(it).resolve("splice-cowork") }.firstOrNull(Files::isExecutable)?.toString()
    }
}
