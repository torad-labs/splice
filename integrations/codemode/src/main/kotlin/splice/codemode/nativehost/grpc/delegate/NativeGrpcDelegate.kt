package splice.codemode.nativehost.grpc.delegate

import io.grpc.StatusRuntimeException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.codemode.nativehost.grpc.NativeGrpcChannel
import splice.codemode.nativehost.grpc.NativeGrpcDeadlines
import splice.codemode.nativehost.grpc.NativeGrpcDelegateSink
import splice.codemode.nativehost.grpc.NativeGrpcProtocolException
import splice.codemode.nativehost.grpc.NativeGrpcRequest
import splice.codemode.nativehost.grpc.NativeGrpcRequests
import splice.codemode.nativehost.grpc.NativeGrpcSession
import splice.codemode.nativehost.trace.NativeTraceSpan
import splice.codemode.nativehost.trace.NativeTracing
import splice.core.util.JsonScalars
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// why: Codex rust-v0.179.0 code-mode/src/grpc_session/mod.rs:92 sets MAX_IN_FLIGHT_COMPLETIONS = 64. More small
// result requests at once can use up the host's HTTP/2 frame budget, and it then drops every session it holds.
private const val NATIVE_GRPC_COMPLETIONS_IN_FLIGHT: Int = 64

/** One host callback the client answers, a tool invocation or a notification, and the job that completes it. A
 *  cancellation can arrive before the job exists, and then the job is cancelled as it starts. */
internal class NativeGrpcDelegate(
    val session: NativeGrpcSession,
    val cell: String,
    val id: String,
    val notification: Boolean,
    val span: NativeTraceSpan? = null,
) {
    private val cancelled = AtomicBoolean()
    private var job: Job? = null

    @Synchronized
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        // A callback whose answer already went out has its outcome. A cell that closes before the host acknowledges
        // that answer does not make it a cancelled tool, so only an undecided callback counts as cancelled.
        span?.let { if (it.outcomeIfUndecided("cancelled")) it.phase(mapOf("tool_cancelled" to 1.0)) }
        job?.cancel()
        if (job == null) span?.close()
    }

    @Synchronized
    fun start(job: Job) {
        this.job = job
        if (cancelled.get()) job.cancel() else job.start()
    }

    fun isCancelled(): Boolean = cancelled.get()
}

/** How a delegate is answered. The client's result goes back to the host as CompleteToolCall, a notification
 *  settles here, and the delegate leaves the pending table once. */
internal class NativeGrpcDelegateCompletions(
    private val channel: NativeGrpcChannel,
    private val scope: CoroutineScope,
    private val sink: NativeGrpcDelegateSink,
    private val tracing: NativeTracing,
    private val pending: ConcurrentHashMap<String, NativeGrpcDelegate>,
) {
    private val completions = ConcurrentHashMap<NativeGrpcDelegate, Job>()
    private val inFlight = Semaphore(NATIVE_GRPC_COMPLETIONS_IN_FLIGHT)

    fun answer(frame: JsonObject): Job? {
        val id = requireNotNull(JsonScalars.str(frame, "id"))
        val delegate = pending[id] ?: return null
        val result = frame.getValue("result").jsonObject
        return completeAsync(id, delegate, result)
    }

    fun completeAsync(id: String, delegate: NativeGrpcDelegate, result: JsonObject): Job {
        delegate.span?.replyReceived()
        val job = scope.launch(
            delegate.span?.coroutineContext ?: kotlin.coroutines.EmptyCoroutineContext,
            start = CoroutineStart.LAZY,
        ) { complete(id, delegate, result) }
        completions[delegate] = job
        job.invokeOnCompletion {
            completions.remove(delegate, job)
            tracing.invocations.remove(id, delegate.span)
            delegate.span?.close()
        }
        delegate.start(job)
        return job
    }

    private suspend fun complete(id: String, delegate: NativeGrpcDelegate, result: JsonObject) {
        if (delegate.isCancelled()) return
        // Codex notifications settle locally; AcknowledgeNotification is a host API for other clients.
        if (delegate.notification) {
            answered(id, delegate, result)
            return
        }
        try {
            val message = NativeGrpcRequests.toolResult(delegate.session.id, delegate.id, result)
            inFlight.withPermit {
                // What the client answered is how the tool ended, decided as the answer goes out and not while it
                // still waits for its turn. The host finishes its cell on this answer, and the cell's closing can
                // reach us before the acknowledgement does; that closing cancels only a callback nothing has decided.
                delegate.span?.outcomeIfUndecided(answerOutcome(result))
                NativeGrpcDeadlines.startup("tool invocation completion") {
                    channel.unary(NativeGrpcRequest("CompleteToolCall", message, delegate.session.route, null))
                }
            }
            answered(id, delegate, result)
        } catch (error: StatusRuntimeException) {
            delegate.span?.outcome("bad")
            // Only cancellation makes a missing invocation benign; an uncancelled failure closes its session.
            if (!delegate.isCancelled()) sink.invalidate(delegate.session, error)
        } catch (error: NativeGrpcProtocolException) {
            delegate.span?.outcome("bad")
            if (!delegate.isCancelled()) sink.invalidate(delegate.session, error)
        }
    }

    private fun answered(id: String, delegate: NativeGrpcDelegate, result: JsonObject) {
        if (pending.remove(id, delegate)) {
            delegate.span?.outcome(answerOutcome(result))
            sink.settled(delegate.session, delegate.cell, delegate.id)
            releaseTrace(id, delegate)
        }
    }

    private fun answerOutcome(result: JsonObject): String =
        if (JsonScalars.str(result, "status") == "error") "bad" else "good"

    fun releaseTrace(id: String, delegate: NativeGrpcDelegate) {
        if (!completions.containsKey(delegate)) tracing.invocations.remove(id, delegate.span)
    }

    /** Cancels every completion still running for [session], before its pending delegates are dropped. */
    fun cancelRunning(session: NativeGrpcSession) {
        completions.keys.filter { it.session === session }.forEach(NativeGrpcDelegate::cancel)
    }
}
