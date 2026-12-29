// NEW: desktop-3p-parity (Nov 23, 2026). The stdio MCP bridge (`splice mcp stdio <name>`): Claude Desktop starts only
// stdio servers from `claude_desktop_config.json`, so for a server Splice hosts, or one the person reaches at a URL,
// Desktop starts this instead. Each line it reads on stdin is one JSON-RPC message, handed to the server; each message
// the server sends, in answer or on its own, is written to stdout as one line. Requests run side by side, as a client
// sends them, and everything else goes in order. A request the server can't take is answered with a JSON-RPC error
// that says why, so the client never waits on a request nobody will answer; nothing it writes carries a header value.
package splice.mcp.harness.stdio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.http.WireJson
import java.io.BufferedReader
import java.io.IOException
import java.io.OutputStream
import kotlin.time.Duration.Companion.seconds

public class McpStdioBridge(
    /** The server's name, as the client's errors and the bridge's own lines on stderr name it. */
    private val name: String,
    private val transport: McpStdioTransport,
    private val io: CoroutineDispatcher,
    private val err: TerminalOutput,
) {
    private val replies = McpStdioReplies()

    /** Set once the bridge is ending, when it closes the server's stream itself. */
    @Volatile
    private var ending = false

    /** Bridges [input] to the server and the server to [output] until [input] ends; false when the server could not
     *  be reached at all, which a client sees as a server that failed to start. */
    public suspend fun run(input: BufferedReader, output: OutputStream): Boolean = coroutineScope {
        val lines = Channel<String>(STDIO_WAITING_LINES)
        // A client that reads slowly slows the server's streams down, rather than have them pile up here.
        val out = TerminalOutput { lines.trySendBlocking(it) }
        val writer = launch(io) {
            try {
                for (line in lines) {
                    output.write((line + "\n").toByteArray(Charsets.UTF_8))
                    output.flush()
                }
            } finally {
                // With no writer left, whoever waits for room is let go.
                lines.cancel()
            }
        }
        val listening = McpStdioListening(this)
        try {
            val refused = opened(out)
            refused?.let { err.line("splice mcp stdio: the MCP server '$name' did not open: $it") }
            if (refused == null) {
                listen(listening, out)
                read(input, out, listening)
            }
            refused == null
        } finally {
            // However the bridge ends, cancelled included, the session is ended and every stream stopped.
            withContext(NonCancellable) {
                end()
                listening.stop()
                lines.close()
                writer.join()
            }
        }
    }

    /** Why the server did not open, in words safe to print, or null when it did. */
    private suspend fun opened(out: TerminalOutput): String? = try {
        transport.open(out)
    } catch (failure: IOException) {
        "it could not be reached (${SafeFailureText.render(failure)})"
    } catch (failure: IllegalArgumentException) {
        "a request to it could not be made (${SafeFailureText.render(failure)})"
    }

    /** The session ended and the server's streams closed, once. */
    private suspend fun end() {
        if (ending) return
        ending = true
        reached("end its session") { transport.close() }
    }

    /** Every line of [input] handed on, until it ends; requests launched side by side, the rest in order. The client
     *  has gone at the end of [input], so what the server has not answered by then gets a bounded time. */
    private suspend fun read(
        input: BufferedReader,
        out: TerminalOutput,
        listening: McpStdioListening,
    ) = coroutineScope {
        // Reading goes on while a message waits for its turn, or the end of [input] would go unseen until then.
        val inbox = McpStdioInbox()
        val delivering = launch {
            supervisorScope {
                var line = inbox.next()
                while (line != null) {
                    val taken = line
                    val request = handle(taken, out, this, listening)
                    if (request == null) inbox.done(taken) else request.invokeOnCompletion { inbox.done(taken) }
                    line = inbox.next()
                }
            }
        }
        try {
            var line = withContext(io) { input.readLine() }
            while (line != null) {
                if (line.isNotBlank() && !inbox.offer(line)) overfull(line, out)
                line = withContext(io) { input.readLine() }
            }
            inbox.close()
            withTimeoutOrNull(STDIO_ANSWER_WITHIN) { delivering.join() }
        } finally {
            if (!delivering.isCompleted) {
                delivering.cancel()
                withContext(NonCancellable) { end() }
            }
        }
    }

    /** [line] not taken, since the server has not taken those before it: a request is told so, and stderr says it. */
    private fun overfull(line: String, out: TerminalOutput) {
        val why = "the MCP server '$name' is not taking messages, and splice holds all it can for it"
        err.line("splice mcp stdio: $why")
        val request = WireJson.fields(line, STDIO_ROUTING_FIELDS)?.takeIf { STDIO_METHOD in it }?.get(STDIO_ID)
        request?.let { out.line(replies.error(it, STDIO_SERVER_ERROR, why)) }
    }

    /** [line] delivered, or for a request the job in [scope] that delivers it beside the lines after it. */
    private suspend fun handle(
        line: String,
        out: TerminalOutput,
        scope: CoroutineScope,
        listening: McpStdioListening,
    ): Job? {
        val message = WireJson.fields(line, STDIO_ROUTING_FIELDS)
        if (message == null) {
            out.line(replies.error(JsonNull, STDIO_PARSE_ERROR, "the line is not a JSON-RPC message"))
            return null
        }
        val method = JsonScalars.str(message, STDIO_METHOD)
        val initialize = method == STDIO_INITIALIZE
        val request = method != null && STDIO_ID in message
        if (request && !initialize) return scope.launch { deliver(message, line, out) }
        deliver(message, line, out)
        if (initialize) listen(listening, out)
        return null
    }

    /** What the server sends on its own, heard under [listening] so the bridge can stop hearing it when it ends. */
    private fun listen(listening: McpStdioListening, out: TerminalOutput) {
        listening.start {
            reached("keep its stream open") {
                try {
                    transport.listen(out)
                } catch (closed: IOException) {
                    if (!ending) throw closed
                }
            }
        }
    }

    /** [message] handed to the server; a request it can't take answered with an error naming why. */
    private suspend fun deliver(message: JsonObject, wire: String, out: TerminalOutput) {
        val request = message[STDIO_ID]?.takeIf { STDIO_METHOD in message }
        val why = try {
            when (val sent = transport.send(message, wire, out)) {
                McpStdioSent.Delivered -> null
                is McpStdioSent.Refused -> "the MCP server '$name' answered HTTP ${sent.status}"
                McpStdioSent.Unanswered -> "the MCP server '$name' took the request without answering it"
            }
        } catch (failure: IOException) {
            "Splice could not reach the MCP server '$name' (${SafeFailureText.render(failure)})"
        } catch (failure: IllegalArgumentException) {
            "Splice could not make the request to '$name' (${SafeFailureText.render(failure)})"
        }
        if (why == null || ending) return
        err.line("splice mcp stdio: $why")
        request?.let { out.line(replies.error(it, STDIO_SERVER_ERROR, why)) }
    }

    /** [step] run, a failure to reach the server said on stderr. */
    private inline fun reached(what: String, step: () -> Unit) {
        val failure = try {
            step()
            null
        } catch (failed: IOException) {
            failed
        } catch (failed: IllegalArgumentException) {
            failed
        }
        failure?.let { err.line("splice mcp stdio: could not $what for '$name' (${SafeFailureText.render(it)})") }
    }
}

// why: enough lines to keep a client that reads at its own pace fed, few enough that a stream it falls behind on waits.
private const val STDIO_WAITING_LINES = 64

// why: a client that closes stdin has gone, though a script piping one request in still reads its answer; five seconds
// covers an ordinary one and lets a server that never answers go.
private val STDIO_ANSWER_WITHIN = 5.seconds

private val STDIO_ROUTING_FIELDS = setOf(STDIO_METHOD, STDIO_ID)

// JSON-RPC's code for a line that is not JSON.
private const val STDIO_PARSE_ERROR = -32_700

// The start of JSON-RPC's range for errors a server defines: here, the server could not be reached or refused.
private const val STDIO_SERVER_ERROR = -32_000
