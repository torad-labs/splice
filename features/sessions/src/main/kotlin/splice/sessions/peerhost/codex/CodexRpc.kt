// NEW: Oct 27, 2026 (docs/peers.md, "A Codex thread as a peer"): the JSON-RPC dialog over a codex peer's WebSocket to
// its app-server. One reader takes every message the app-server sends: an answer goes to the request waiting on its id,
// a notification about its thread's life to [CodexRpc.notifications], and a request the app-server makes of this client
// is refused, as the helper answers no approval and grants no tool. A request whose connection closed before it went
// out says so, apart from one that went out and got no answer, because only the first is certainly not in the thread.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// why: JSON-RPC 2.0's "method not found", the answer to a request this client does not serve.
private const val METHOD_NOT_FOUND = -32_601

// why: a notification or a refusal is a few hundred bytes; one still unwritten after 5 s is to an app-server that
// stopped reading.
private const val CONTROL_WRITE_TIMEOUT_MS = 5_000L

private const val JSONRPC = "jsonrpc"
private const val VERSION = "2.0"
private const val ID = "id"
private const val METHOD = "method"
private const val PARAMS = "params"
private const val RESULT = "result"
private const val FAILURE = "error"
private const val MESSAGE = "message"
private const val CODE = "code"

// why: a thread changes status a few times a turn, so 32 is many turns unread. The newest are kept, as they say how the
// thread stands now.
private const val EVENT_BACKLOG = 32

/** A notification the app-server sent: its method and params. */
internal data class CodexEvent(public val method: String, public val params: JsonObject?)

/** What a request came to. */
internal sealed class CodexAnswer {
    data class Result(public val value: JsonElement) : CodexAnswer()

    data class Error(public val message: String) : CodexAnswer()

    /** No answer: [sent] once writing the request began, as the app-server may then have acted on it. */
    data class Lost(public val reason: String, public val sent: Boolean) : CodexAnswer()
}

internal class CodexRpc(private val socket: CodexSocket, private val io: CoroutineDispatcher) {
    private val json = SpliceJson.ignoreUnknown
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<CodexAnswer>>()
    private val ids = AtomicLong(1L)
    private val events = Channel<CodexEvent>(EVENT_BACKLOG, BufferOverflow.DROP_OLDEST)

    @Volatile
    private var open: Boolean = true

    /** The latest status changes and close of the thread [read] follows, in order; it ends when the connection does. */
    public val notifications: ReceiveChannel<CodexEvent> get() = events

    /** Reads until the connection ends, keeping what the app-server says of [thread]'s life, then fails every request
     *  still waiting. Answers why it ended. */
    public suspend fun read(thread: String): String {
        val ended = try {
            var message = runInterruptible(io) { socket.receive() }
            while (message != null) {
                dispatch(message, thread)
                message = runInterruptible(io) { socket.receive() }
            }
            "the app-server closed the connection"
        } catch (failure: IOException) {
            "the connection to the app-server failed: ${failure.message}"
        }
        closed(ended)
        return ended
    }

    /** Sends [method] with [params] and waits for its answer, both within [timeoutMs]. A request that could not be
     *  written whole ends the connection, as nothing can follow a broken frame. */
    public suspend fun request(method: String, params: JsonObject, timeoutMs: Long): CodexAnswer {
        val id = ids.getAndIncrement()
        val answer = CompletableDeferred<CodexAnswer>()
        pending[id] = answer
        val message = buildJsonObject {
            put(JSONRPC, VERSION)
            put(ID, id)
            put(METHOD, method)
            put(PARAMS, params)
        }
        try {
            if (!open) return CodexAnswer.Lost("the connection to the app-server had closed", sent = false)
            var written = false
            val got = withTimeoutOrNull(timeoutMs) {
                val unwritten = write(message)
                written = unwritten == null
                if (unwritten == null) answer.await() else CodexAnswer.Lost(unwritten, sent = true)
            }
            if (!written) close()
            val missing = if (written) "answer" else "take"
            val waited = Duration.ofMillis(timeoutMs).toSeconds()
            return got ?: CodexAnswer.Lost("the app-server did not $missing $method in $waited s", sent = true)
        } finally {
            pending.remove(id)
        }
    }

    /** Sends a notification; why it could not go, or null. */
    public suspend fun notify(method: String): String? = control(
        buildJsonObject {
            put(JSONRPC, VERSION)
            put(METHOD, method)
        },
    )

    public fun close() {
        open = false
        socket.close()
    }

    /** Writes a message that gets no answer; why it could not go, or null. The reader waits for its own refusals, so an
     *  app-server that stopped reading ends the connection rather than hold every answer behind them. */
    private suspend fun control(message: JsonObject): String? {
        var unwritten: String? = "the app-server stopped reading"
        withTimeoutOrNull(CONTROL_WRITE_TIMEOUT_MS) { unwritten = write(message) }
        if (unwritten != null) close()
        return unwritten
    }

    /** Writes [message]; why it could not be written, or null. */
    private suspend fun write(message: JsonObject): String? = try {
        runInterruptible(io) { socket.send(JsonWire.string(message)) }
        null
    } catch (failure: IOException) {
        "the request could not be written: ${failure.message}"
    }

    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("peer.codex_rpc.parse_json", failure)
        null
    }

    private suspend fun dispatch(text: String, thread: String) {
        val message = parse(text) ?: return
        val id = message[ID]?.takeIf { it != JsonNull }
        val method = JsonScalars.str(message, METHOD)
        when {
            method != null && id != null -> refuse(id)
            method != null -> notified(CodexEvent(method, message[PARAMS] as? JsonObject), thread)
            else -> answered(message)
        }
    }

    /** Keeps [event] when it is about [thread]'s life. An app-server reports every thread and every piece of a turn. */
    private fun notified(event: CodexEvent, thread: String) {
        val life = event.method == THREAD_STATUS_CHANGED || event.method == THREAD_CLOSED
        if (life && JsonScalars.str(event.params, CODEX_THREAD_ID_FIELD) == thread) events.trySend(event)
    }

    private fun answered(message: JsonObject) {
        val id = JsonScalars.long(message, ID) ?: return
        val error = message[FAILURE] as? JsonObject
        val result = message[RESULT]
        val answer = when {
            error != null -> CodexAnswer.Error(JsonScalars.str(error, MESSAGE) ?: "the app-server refused the request")
            result != null -> CodexAnswer.Result(result)
            else -> CodexAnswer.Error("the app-server answered with neither a result nor an error")
        }
        pending.remove(id)?.complete(answer)
    }

    /** A request the app-server made of this client, such as an approval: the helper serves none. */
    private suspend fun refuse(id: JsonElement) {
        control(
            buildJsonObject {
                put(JSONRPC, VERSION)
                put(ID, id)
                put(
                    FAILURE,
                    buildJsonObject {
                        put(CODE, METHOD_NOT_FOUND)
                        put(MESSAGE, JsonPrimitive("a Splice codex peer answers no requests from the app-server"))
                    },
                )
            },
        )
    }

    private fun closed(reason: String) {
        open = false
        events.close()
        pending.values.forEach { it.complete(CodexAnswer.Lost(reason, sent = true)) }
        pending.clear()
    }
}
