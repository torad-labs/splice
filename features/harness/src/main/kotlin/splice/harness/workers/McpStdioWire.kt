// NEW: the harness (docs/specs/harness.md, decision 13). A server the session's folder declares with a command: splice
// starts it in that folder for the call, speaks to it one JSON-RPC message a line, and stops it, and what it started
// under it, when the call ends.
package splice.harness.workers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import splice.core.parse.lenientJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Starts [command] in [folder], its environment the daemon's with [env] over it; throws [IOException] when it cannot
 *  be started. Its stderr is not read: a server's own words may hold anything. */
internal class McpStdioWire(
    command: List<String>,
    env: Map<String, String>,
    folder: Path,
    private val io: CoroutineDispatcher,
) : McpWire {
    private val answers = McpAnswers()
    private val incoming = Channel<JsonObject>(Channel.UNLIMITED)
    private val process: Process = ProcessRunner().pipe(command, ProcessContext(folder, env))
    private val stdin = process.outputStream

    init {
        Executors.defaultThreadFactory().newThread(::pump).apply {
            isDaemon = true
            name = "harness-mcp-stdout"
        }.start()
    }

    /** Reads the server's lines until it ends; a line that is not a JSON object is not a message. */
    private fun pump() {
        try {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                JsonScalars.objectOrNull(lenientJson, line.trim())?.let { incoming.trySend(it) }
            }
        } catch (failure: IOException) {
            // the process is gone: nothing more arrives
            HandledFailures.record("mcp_stdio_wire.pump", failure)
        } finally {
            incoming.close()
        }
    }

    /** The write blocks while the server reads nothing, and only the server's end frees it: a call stopped meanwhile
     *  ends the server here. */
    override suspend fun post(message: JsonObject): Unit = coroutineScope {
        val writing = async(io) {
            Cancellables.runCatchingCancellable {
                stdin.write(JsonWire.bytes(message))
                stdin.write(LINE_END)
                stdin.flush()
            }
        }
        val written = try {
            writing.await()
        } finally {
            if (!writing.isCompleted) end(graceMs = 0)
        }
        written.getOrElse { throw McpWireFailure("it stopped listening", it) }
    }

    override suspend fun ask(request: JsonObject, heard: McpHeard): JsonObject? {
        post(request)
        val id = request["id"]
        while (true) {
            val message = incoming.receiveCatching().getOrNull() ?: return null
            if (answers.to(id, message)) return message
            heard.heard(message)
        }
    }

    /** Closes the server's input, then stops it: one that ends on its input closing, as most do, has been told it is
     *  cancelled and gets to end by itself. */
    override fun close() {
        incoming.close()
        try {
            stdin.close()
        } catch (failure: IOException) {
            // already closed by the server's exit
            HandledFailures.record("mcp_stdio_wire.close_stdin", failure)
        }
        end(SERVER_EXIT_GRACE_MS)
    }

    /** Ends the server once it has had [graceMs] to leave, and everything it started: it is often a launcher (`npx`,
     *  `uvx`) over the program.
     *
     *  It is killed through its handle, which only signals. [Process.destroyForcibly] also closes its input, which
     *  waits for a write under way, and a program that inherited the input keeps that write stuck until it dies too. */
    private fun end(graceMs: Long) {
        val started = process.descendants().toList()
        if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS)) process.toHandle().destroyForcibly()
        started.forEach { it.destroyForcibly() }
    }
}

private val LINE_END = "\n".toByteArray()

/** why: long enough for a server to read a last line and leave, short enough that one that never leaves is not
 *  waited for. */
private const val SERVER_EXIT_GRACE_MS = 300L
