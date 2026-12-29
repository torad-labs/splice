// NEW: the Context Getter (docs/specs/harness.md, decisions 6 and 9). One run of the gatherer: a `claude -p` splice
// starts and owns. Its input goes in on stdin, its stream is read line by line (each `tool_use_summary` a progress
// message, the `result` its end), and a cancelled call (the time limit, the client leaving, the head stopping) ends it
// and everything it started. Its own deadline (GathererDeadline) ends it if the daemon cannot.
package splice.harness.workers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.parse.lenientJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** What the gatherer is started as: its words, the environment over the daemon's (its [unset] removed first), the
 *  folder it runs in and what it reads on stdin. */
internal data class GathererCommand(
    val argv: List<String>,
    val env: Map<String, String>,
    val unset: List<String>,
    val folder: Path,
    val input: String,
)

internal class GathererRun(private val io: CoroutineDispatcher) {
    private val lines = WorkerLines()

    /** Runs [command] to its end, under a deadline of its own past [limitS] that holds even if the daemon is killed. */
    suspend fun run(command: GathererCommand, limitS: Int, progress: WorkerProgress): WorkerEnd {
        val context = ProcessContext(command.folder, command.env, command.unset)
        val builder = ProcessRunner().prepare(SpawnRequest(command.argv, context, ProcessBuilder.Redirect.PIPE))
        val env = builder.environment()
        // found on the PATH the gatherer itself runs with
        builder.command(GathererDeadline.around(command.argv, limitS, env[PATH]))
        val process = try {
            builder.start()
        } catch (failure: IOException) {
            HandledFailures.record("gatherer_run.start", failure)
            return WorkerEnd.Failed("it could not be started")
        }
        return coroutineScope {
            // The read blocks on the process's own pipe, so it is the process ending that ends it: a cancelled call
            // ends the process here, and the read sees its stream close.
            val reading = async(io) { read(process, progress) }
            // Beside the read: a gatherer may fill its output before it has taken all of its input.
            launch(io) { write(process, command.input) }
            try {
                reading.await()
            } finally {
                end(process)
            }
        }
    }

    private fun write(process: Process, input: String) {
        try {
            process.outputStream.use { it.write(input.toByteArray(StandardCharsets.UTF_8)) }
        } catch (failure: IOException) {
            // it stopped reading its input: what it does next is read from its stream and its exit as any other run
            HandledFailures.record("gatherer_run.write_stdin", failure)
        }
    }

    private fun read(process: Process, progress: WorkerProgress): WorkerEnd {
        var result: WorkerEnd? = null
        process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { stream ->
            stream.forEach { line -> heard(line, progress)?.let { result = result ?: it } }
        }
        val code = process.waitFor()
        return result ?: if (code != 0) WorkerEnd.Failed("it exited with code $code") else lines.unended()
    }

    /** What one line of the stream says: its end, or null for a progress message or a line that ends nothing. */
    private fun heard(line: String, progress: WorkerProgress): WorkerEnd? {
        val event = JsonScalars.objectOrNull(lenientJson, line.trim()) ?: return null
        return when (JsonScalars.str(event, "type")) {
            SUMMARY -> null.also { JsonScalars.str(event, "summary")?.takeIf(String::isNotBlank)?.let(progress::said) }
            RESULT -> {
                val failed = (event["is_error"] as? JsonPrimitive)?.booleanOrNull == true
                val text = JsonScalars.str(event, "result")
                if (failed || text == null) WorkerEnd.Failed("it ended in an error") else WorkerEnd.Result(text)
            }
            else -> null
        }
    }

    /** Ends [process] and everything it started (the tools and servers a Claude Code session runs): asked first, then
     *  made to, once a short grace has passed. Nothing for a process that already ended. */
    private fun end(process: Process) {
        if (!process.isAlive) return
        // read before the parent goes, which hands its children to another parent
        val started = process.descendants().toList()
        process.destroy()
        started.forEach { it.destroy() }
        if (!process.waitFor(SESSION_STOP_GRACE_MS, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        started.filter { it.isAlive }.forEach { it.destroyForcibly() }
    }
}

private const val PATH = "PATH"

/** why: Claude Code's stream-json event types for a tool-use summary and the run's end (2.1.326). */
private const val SUMMARY = "tool_use_summary"
private const val RESULT = "result"

/** why: a Claude Code session asked to stop flushes and exits well within this; one that does not is killed. */
private const val SESSION_STOP_GRACE_MS = 2_000L
