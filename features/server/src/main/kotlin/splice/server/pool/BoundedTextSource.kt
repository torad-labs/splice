// Single bounded file / HTTP(S) / shell-free command reader shared by UpstreamDirectorySource and UpstreamStateSource.
// No caller credentials are forwarded, stderr is discarded, and output is strictly size- and time-bounded.
package splice.server.pool

import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.process.ProcessTree
import splice.core.util.MonoClock
import splice.http.HttpClients
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.upstream.transport.JdkLocalHttp
import splice.upstream.transport.LocalHttpBodyTooLarge
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// why: drain stdout during the timed wait to let a child write more than the pipe can hold.
internal const val STDOUT_DRAIN_MS = 25L

internal data class BoundedTextSpec(
    val file: String?,
    val url: String?,
    val command: List<String>?,
    val noun: String,
    val maxBytes: Int,
    val timeoutSeconds: Long,
)

internal class BoundedTextSource(
    private val spec: BoundedTextSpec,
    private val configDir: Path,
) {
    private val http = lazy {
        HttpClients().jdk(Duration.ofSeconds(spec.timeoutSeconds))
    }

    // A file system that has stopped answering holds the thread that asked it, whatever interrupts it, so a file is
    // read on a thread of the source's own and only waited for here.
    private val files = lazy {
        val threads = Executors.defaultThreadFactory()
        Executors.newSingleThreadExecutor { task ->
            threads.newThread(task).apply {
                name = "splice-${spec.noun}-file"
                isDaemon = true
            }
        }
    }

    // The read a caller stopped waiting for, which the next one waits on in turn.
    private var unanswered: Future<String>? = null
    private val oversized = "${spec.noun} output is too large"
    private val httpTimeout = "${spec.noun} HTTP request timed out"

    suspend fun read(): String {
        val file = spec.file
        val url = spec.url
        return when {
            file != null -> runInterruptible { awaitFile(configDir.resolve(file)) }
            url != null -> readUrl(url.trim())
            else -> runInterruptible { readCommand(checkNotNull(spec.command)) }
        }
    }

    fun diagnosis(failure: Throwable): String = when {
        failure is BoundedTextReadFailure -> failure.reason
        failure is LocalHttpBodyTooLarge -> oversized
        failure is HttpTimeoutException -> httpTimeout
        spec.file != null -> "could not read ${spec.noun} file"
        spec.url != null -> "${spec.noun} HTTP request failed"
        else -> "could not run ${spec.noun} command or read its output"
    }

    fun close() {
        if (http.isInitialized()) http.value.shutdownNow()
        if (files.isInitialized()) files.value.shutdownNow()
    }

    private fun awaitFile(path: Path): String {
        val read = unanswered ?: files.value.submit(Callable { readFile(path) })
        unanswered = read
        val text = try {
            read.get(spec.timeoutSeconds, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            unanswered = null
            throw checkNotNull(failure.cause) { "a failed file read names no cause: $failure" }
        } catch (failure: TimeoutException) {
            throw BoundedTextReadFailure("${spec.noun} file read timed out", failure)
        }
        unanswered = null
        return text
    }

    private fun readFile(path: Path): String {
        if (!Files.isRegularFile(path)) {
            throw BoundedTextReadFailure("${spec.noun} file is missing or not a regular file")
        }
        return Files.newInputStream(path).use {
            val bytes = it.readNBytes(spec.maxBytes + 1)
            if (bytes.size > spec.maxBytes) throw BoundedTextReadFailure(oversized)
            bytes.decodeToString(throwOnInvalidSequence = true)
        }
    }

    private suspend fun readUrl(url: String): String {
        val response = withTimeoutOrNull(TimeUnit.SECONDS.toMillis(spec.timeoutSeconds)) {
            runInterruptible { JdkLocalHttp(client = http.value).getBounded(url, spec.maxBytes) }
        } ?: throw BoundedTextReadFailure(httpTimeout)
        if (response.status !in HTTP_OK until HTTP_MULT_CHOICE) {
            throw BoundedTextReadFailure("${spec.noun} URL returned HTTP ${response.status}")
        }
        return response.body
    }

    private fun readCommand(argv: List<String>): String {
        val process = ProcessRunner().pipe(argv, ProcessContext(configDir, inherit = false))
        return try {
            process.outputStream.close()
            process.inputStream.use { commandOutput(process, it) }
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
        }
    }

    private fun commandOutput(process: Process, stdout: InputStream): String {
        val deadline = MonoClock.nowMs() + TimeUnit.SECONDS.toMillis(spec.timeoutSeconds)
        val bytes = ByteArrayOutputStream()
        do {
            drain(stdout, bytes)
            val remaining = deadline - MonoClock.nowMs()
            if (remaining <= 0) throw BoundedTextReadFailure("${spec.noun} command timed out")
        } while (!process.waitFor(minOf(remaining, STDOUT_DRAIN_MS), TimeUnit.MILLISECONDS))
        val exit = process.exitValue()
        if (exit != 0) throw BoundedTextReadFailure("${spec.noun} command exited $exit")
        drain(stdout, bytes)
        return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    // Read only buffered bytes: waiting for EOF could hang on a descriptor inherited by a child.
    private fun drain(stdout: InputStream, bytes: ByteArrayOutputStream) {
        val available = stdout.available()
        if (available > spec.maxBytes - bytes.size()) throw BoundedTextReadFailure(oversized)
        if (available > 0) bytes.write(stdout.readNBytes(available))
    }
}

private class BoundedTextReadFailure(val reason: String, cause: Throwable? = null) : IOException(reason, cause)
