package splice.control.mcp.hosted

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.control.mcp.CANCELLED_NOTIFICATION
import splice.control.mcp.HostClock
import splice.control.mcp.HostedServer
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.ListingAsk
import splice.control.mcp.McpCallProgressKey
import splice.control.mcp.McpCancellation
import splice.control.mcp.McpChildWriter
import splice.control.mcp.McpHostConfig
import splice.control.mcp.McpResult
import splice.control.mcp.McpWriteTarget
import splice.control.mcp.Pending
import splice.control.mcp.ProgressTokens
import splice.control.mcp.RPC_SERVER_ERROR
import splice.control.mcp.RPC_SERVER_EXITED
import splice.control.mcp.RPC_TIMED_OUT
import splice.control.mcp.observation.McpPerfContextKey
import splice.control.mcp.observation.McpPerfObservations
import splice.core.util.LogSink
import splice.core.util.MonoClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val SESSION_ENDED = "session ended"

/** Owns client request and notification forwarding once the host has ensured the child is started. */
internal class HostedClientCalls(
    private val name: String,
    private val runtime: Runtime,
    private val ids: AtomicLong,
    private val pending: ConcurrentHashMap<Long, Pending>,
    private val reservations: ConcurrentHashMap<RequestId, Pending>,
    private val progress: ProgressTokens,
) {
    internal class Deadline(
        private val clock: HostClock,
        budget: Duration,
    ) {
        private val expiresAt = clock.millis() + budget.inWholeMilliseconds

        fun remaining(): Duration = (expiresAt - clock.millis()).coerceAtLeast(0L).milliseconds
    }

    internal fun interface Target {
        fun target(): McpWriteTarget?
    }

    internal data class Runtime(
        val config: McpHostConfig,
        val codec: JsonRpcCodec,
        val writer: McpChildWriter,
        val target: Target,
        val log: LogSink,
    )

    internal data class RequestId(val sessionId: String, val clientId: JsonElement)

    private data class Forward(
        val server: String,
        val hostId: Long,
        val child: Process,
        val request: JsonObject,
        val pending: Pending,
        val clientId: JsonElement,
    )

    /** [server] is the name the session was opened on, one of the names this process serves. */
    suspend fun forward(
        server: String,
        sessionId: String,
        clientId: JsonElement,
        request: JsonObject,
    ): JsonObject {
        val deadline = Deadline(runtime.config.clock, runtime.config.requestTimeout())
        val hostId = ids.getAndIncrement()
        val (out, token) = progress.outbound(request, hostId)
        val slot = Pending(
            sessionId,
            clientId,
            token,
            coroutineContext[McpPerfContextKey]?.invocation?.transfer(),
            coroutineContext[McpCallProgressKey],
        )
        val reservation = RequestId(sessionId, clientId)
        if (reservations.putIfAbsent(reservation, slot) != null) {
            slot.observations?.finish("bad")
            return runtime.codec.error(
                clientId,
                RPC_SERVER_EXITED,
                "request id is already in flight for this session",
            )
        }
        val child = runtime.target.target()?.child
        if (child == null) {
            reservations.remove(reservation, slot)
            slot.observations?.finish("bad")
            return runtime.codec.error(clientId, RPC_SERVER_EXITED, "hosted MCP server '$server' is not ready")
        }
        val forwarded = Forward(server, hostId, child, out, slot, clientId)
        pending[hostId] = slot
        return try {
            awaitAnswer(forwarded, deadline).also { answer ->
                HostedMcpResults(server, runtime.config.runtime, runtime.log).capture(request, answer)
            }
        } catch (error: CancellationException) {
            slot.terminateProgress()
            slot.observations?.cancel()
            throw error
        }
    }

    private suspend fun awaitAnswer(forwarded: Forward, deadline: Deadline): JsonObject {
        val writeBudget = deadline.remaining()
        if (writeBudget <= Duration.ZERO) {
            forwarded.pending.observations?.timeout()
            settle(forwarded.hostId, forwarded.pending, "bad")
            return unanswered(forwarded)
        }
        val delivered = runtime.writer.request(
            runtime.codec.withId(forwarded.request, JsonPrimitive(forwarded.hostId)),
            forwarded.hostId,
            forwarded.child,
            writeBudget,
            forwarded.pending.observations,
        )
        val answerBudget = deadline.remaining()
        // A charged wire ID stays cancelable until it is answered, cancelled, or this exact generation exits.
        return when {
            !delivered -> undelivered(forwarded)
            answerBudget <= Duration.ZERO -> timedOut(forwarded)
            else -> withTimeoutOrNull(answerBudget) { forwarded.pending.answer.await() }
                ?: timedOut(forwarded)
        }
    }

    suspend fun notify(sessionId: String, msg: JsonObject): McpResult<Boolean> {
        val cancels = runtime.codec.method(msg) == CANCELLED_NOTIFICATION
        val cancellation = if (cancels) progress.cancellation(sessionId, msg, pending, runtime.codec) else null
        val child = runtime.target.target()?.child
        return when {
            cancels && cancellation == null -> McpResult.Served(true)
            child == null -> McpResult.Refused("hosted MCP server '$name' is not ready")
            else -> {
                val out = cancellation?.message ?: msg
                val delivered = runtime.writer.notify(out, child, runtime.config.requestTimeout())
                if (delivered) cancellation?.let(::cancelled)
                McpResult.Served(delivered)
            }
        }
    }

    /** A server that keeps MCP's cancellation rule never answers a cancelled request, so the delivered cancel settles
     *  it and ends its caller's wait. */
    private fun cancelled(cancellation: McpCancellation) {
        val slot = cancellation.slot
        settle(cancellation.hostId, slot, "cancelled")
        slot.answer.complete(
            runtime.codec.error(slot.clientId, RPC_SERVER_ERROR, "the client cancelled this request"),
        )
    }

    /** Nobody is left to read the answers of a session that ended, so its calls end here and the child is told to stop
     *  working on them. An accepted cancel releases the write slot, as on a timeout. */
    fun endSession(sessionId: String) {
        val child = runtime.target.target()?.child
        pending.filterValues { it.sessionId == sessionId }.forEach { (hostId, slot) ->
            val cancel = runtime.codec.cancel(JsonPrimitive(hostId), SESSION_ENDED)
            if (child != null && runtime.writer.post(cancel, child, runtime.config.requestTimeout())) {
                runtime.writer.settled(hostId)
            }
            if (pending.remove(hostId, slot)) {
                reservations.remove(RequestId(slot.sessionId, slot.clientId), slot)
                slot.fail(runtime.codec, SESSION_ENDED)
            }
        }
    }

    /** Releases one request's write slot and ids. An answer that still comes for it finds no owner and is dropped. */
    private fun settle(hostId: Long, slot: Pending, outcome: String) {
        runtime.writer.settled(hostId)
        if (pending.remove(hostId, slot)) {
            reservations.remove(RequestId(slot.sessionId, slot.clientId), slot)
            slot.observations?.finish(outcome)
        }
    }

    private fun undelivered(forwarded: Forward): JsonObject {
        val hostId = forwarded.hostId
        val slot = forwarded.pending
        // A writer admission refusal never owned this wire id. A failed write keeps it charged for its
        // exact generation, so cancellation and eventual child-exit cleanup remain available.
        val unsent = hostId !in runtime.writer.unsettled && pending.remove(hostId, slot)
        if (unsent) {
            reservations.remove(RequestId(slot.sessionId, slot.clientId), slot)
            slot.observations?.finish("bad")
        }
        return runtime.codec.error(
            forwarded.clientId,
            RPC_SERVER_EXITED,
            if (unsent) {
                "hosted MCP server '${forwarded.server}' cannot take another request now; this one was not sent"
            } else {
                "request delivery was not confirmed; outcome unknown, not replayed"
            },
        )
    }

    /** The caller stops waiting here, so the child is told to stop working. The accepted cancel settles the request. */
    private fun timedOut(forwarded: Forward): JsonObject {
        val slot = forwarded.pending
        slot.terminateProgress()
        slot.observations?.timeout()
        val cancel = runtime.codec.timedOutCancel(JsonPrimitive(forwarded.hostId))
        if (runtime.writer.post(cancel, forwarded.child, runtime.config.requestTimeout())) {
            settle(forwarded.hostId, slot, "bad")
        }
        return unanswered(forwarded)
    }

    private fun unanswered(forwarded: Forward): JsonObject = runtime.codec.error(
        forwarded.clientId,
        RPC_TIMED_OUT,
        "hosted MCP server '${forwarded.server}' did not answer in time",
    )

    internal class Client(
        private val host: HostedServer,
        private val calls: HostedClientCalls,
    ) {
        suspend fun call(
            server: String,
            sessionId: String,
            clientId: JsonElement,
            request: JsonObject,
        ): JsonObject {
            val warm = host.alive
            val started = MonoClock.nowMs()
            when (val up = host.ensureStarted()) {
                is McpResult.Refused -> return host.codec.error(clientId, RPC_SERVER_ERROR, up.reason)
                is McpResult.Served -> Unit
            }
            coroutineContext[McpPerfContextKey]?.invocation?.phase(
                mapOf("tool_cold_start_ms" to if (warm) 0.0 else McpPerfObservations.elapsed(started)),
            )
            val ask = ListingAsk { calls.forward(server, sessionId, clientId, request) }
            return host.tools.answer(request, clientId, ask)
        }

        suspend fun notify(sessionId: String, msg: JsonObject): McpResult<Boolean> {
            if (host.codec.method(msg) == "notifications/initialized") return McpResult.Served(true)
            return when (val up = host.ensureStarted()) {
                is McpResult.Refused -> up
                is McpResult.Served -> calls.notify(sessionId, msg)
            }
        }
    }
}
