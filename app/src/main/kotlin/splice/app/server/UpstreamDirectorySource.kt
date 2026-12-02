package splice.app.server

import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.provider.local.JdkLocalHttp
import splice.app.provider.local.LocalHttpBodyTooLarge
import splice.core.process.ProcessTree
import splice.core.topology.ServerUpstreamSource
import splice.core.util.MonoClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Reads a provider's live upstream directory from a file, HTTP(S) URL, or shell-free command. No caller credentials
 *  are forwarded and neither stderr nor raw source text enters diagnostics. */
internal class UpstreamDirectorySource(private val config: ServerUpstreamSource, private val configDir: Path) {
    private val http = lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(DIRECTORY_TIMEOUT_S)).build() }

    suspend fun read(): String {
        val file = config.file
        val url = config.url
        return when {
            file != null -> runInterruptible { file(configDir.resolve(file)) }
            url != null -> url(url.trim())
            else -> runInterruptible { command(checkNotNull(config.command)) }
        }
    }

    fun diagnosis(failure: Throwable): String = when {
        failure is DirectoryReadFailure -> failure.reason
        failure is LocalHttpBodyTooLarge -> OVERSIZED_DIRECTORY_OUTPUT
        failure is HttpTimeoutException -> HTTP_DIRECTORY_TIMEOUT
        config.file != null -> "could not read upstreams file"
        config.url != null -> "upstreams HTTP request failed"
        else -> "could not run upstreams command or read its output"
    }

    fun close() {
        if (http.isInitialized()) http.value.shutdownNow()
    }

    private fun file(path: Path): String {
        if (!Files.isRegularFile(path)) throw DirectoryReadFailure("upstreams file is missing or not a regular file")
        return text(path)
    }

    private suspend fun url(url: String): String {
        val response = withTimeoutOrNull(TimeUnit.SECONDS.toMillis(DIRECTORY_TIMEOUT_S)) {
            runInterruptible { JdkLocalHttp(client = http.value).getBounded(url, MAX_DIRECTORY_BYTES) }
        } ?: throw DirectoryReadFailure(HTTP_DIRECTORY_TIMEOUT)
        if (response.status !in HTTP_OK until HTTP_MULT_CHOICE) {
            throw DirectoryReadFailure("upstreams URL returned HTTP ${response.status}")
        }
        return response.body
    }

    private fun command(argv: List<String>): String {
        val process = ProcessBuilder(argv).directory(configDir.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().clear() }
            .start()
        return try {
            process.outputStream.close()
            process.inputStream.use { commandOutput(process, it) }
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
        }
    }

    private fun commandOutput(process: Process, stdout: InputStream): String {
        val deadline = MonoClock.nowMs() + TimeUnit.SECONDS.toMillis(DIRECTORY_TIMEOUT_S)
        val bytes = ByteArrayOutputStream()
        do {
            drain(stdout, bytes)
            val remaining = deadline - MonoClock.nowMs()
            if (remaining <= 0) throw DirectoryReadFailure("upstreams command timed out")
        } while (!process.waitFor(minOf(remaining, STDOUT_DRAIN_MS), TimeUnit.MILLISECONDS))
        val exit = process.exitValue()
        if (exit != 0) throw DirectoryReadFailure("upstreams command exited $exit")
        drain(stdout, bytes)
        return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    // Read only buffered bytes: waiting for EOF could hang on a descriptor inherited by a child.
    private fun drain(stdout: InputStream, bytes: ByteArrayOutputStream) {
        val available = stdout.available()
        if (available > MAX_DIRECTORY_BYTES - bytes.size()) throw DirectoryReadFailure(OVERSIZED_DIRECTORY_OUTPUT)
        if (available > 0) bytes.write(stdout.readNBytes(available))
    }

    private fun text(path: Path): String = Files.newInputStream(path).use {
        val bytes = it.readNBytes(MAX_DIRECTORY_BYTES + 1)
        if (bytes.size > MAX_DIRECTORY_BYTES) throw DirectoryReadFailure(OVERSIZED_DIRECTORY_OUTPUT)
        bytes.decodeToString(throwOnInvalidSequence = true)
    }
}

private class DirectoryReadFailure(val reason: String) : IOException(reason)

// why: a stalled directory read must not delay the next poll or daemon shutdown.
private const val DIRECTORY_TIMEOUT_S = 5L

// why: bound external upstream directory payloads while leaving ample room for dozens of server entries.
private const val MAX_DIRECTORY_BYTES = 65_536

private const val OVERSIZED_DIRECTORY_OUTPUT = "upstreams output is too large"
private const val HTTP_DIRECTORY_TIMEOUT = "upstreams HTTP request timed out"
