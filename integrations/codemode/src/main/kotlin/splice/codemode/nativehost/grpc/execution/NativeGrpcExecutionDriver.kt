package splice.codemode.nativehost.grpc.execution

import com.google.protobuf.DynamicMessage
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.codemode.nativehost.NATIVE_MAX_FRAME_BYTES
import splice.codemode.nativehost.NativeOperation
import splice.codemode.nativehost.grpc.NativeGrpcChannel
import splice.codemode.nativehost.grpc.NativeGrpcDeadlines
import splice.codemode.nativehost.grpc.NativeGrpcErrors
import splice.codemode.nativehost.grpc.NativeGrpcExecutions
import splice.codemode.nativehost.grpc.NativeGrpcFields
import splice.codemode.nativehost.grpc.NativeGrpcFrames
import splice.codemode.nativehost.grpc.NativeGrpcProtocolException
import splice.codemode.nativehost.grpc.NativeGrpcRequest
import splice.codemode.nativehost.grpc.NativeGrpcResponses
import splice.codemode.nativehost.grpc.NativeGrpcRunSink
import splice.codemode.nativehost.grpc.NativeGrpcSession
import splice.codemode.nativehost.grpc.NativeGrpcStream
import splice.codemode.nativehost.grpc.state.NativeGrpcAbandonedCells
import splice.codemode.nativehost.trace.NativeTraceSpan
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** One execution's Execute stream. Acceptance precedes its separately observed outcome, and the source is never
 *  replayed after dispatch. */
internal class NativeGrpcExecutionDriver(
    private val channel: NativeGrpcChannel,
    private val scope: CoroutineScope,
    private val executions: NativeGrpcExecutions,
    private val sink: NativeGrpcRunSink,
) {
    suspend fun drive(run: NativeGrpcExecutionRun) {
        try {
            bounded(run.request)
            NativeGrpcStream(
                channel,
                NativeGrpcRequest("Execute", run.request, run.session.route, null, run.span.traceparent),
            ).use { stream ->
                run.stream = stream
                NativeGrpcDeadlines.startup("execution") { stream.opened() }
                run.activity = "execution starting event"
                if (admit(run, stream)) {
                    run.activity = "execution outcome"
                    outcome(run, stream)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: StatusRuntimeException) {
            failed(run, error, endsSession = NativeGrpcErrors.endsSession(run.session, error))
        } catch (error: NativeGrpcProtocolException) {
            failed(run, error, error.invalidatesSession)
        } catch (error: IOException) {
            failed(run, error, endsSession = true)
        } catch (error: IllegalArgumentException) {
            failed(run, error, endsSession = true)
        } catch (error: IllegalStateException) {
            failed(run, error, endsSession = true)
        }
    }

    private fun failed(run: NativeGrpcExecutionRun, error: Throwable, endsSession: Boolean) {
        if (endsSession) sink.withdraw(run.session)
        fail(run, error)
        if (endsSession) sink.invalidate(run.session, error)
    }

    // PORT-OF: grpc_session/operations.rs execute, which refuses an oversized request by name. Sent anyway, it
    // would read as a lost connection.
    private fun bounded(request: DynamicMessage) {
        val encoded = request.serializedSize
        if (encoded > NATIVE_MAX_FRAME_BYTES) {
            throw NativeGrpcProtocolException(
                "code-mode execute request of $encoded encoded bytes exceeds the gRPC message limit of " +
                    "$NATIVE_MAX_FRAME_BYTES bytes",
            )
        }
    }

    private suspend fun admit(run: NativeGrpcExecutionRun, stream: NativeGrpcStream): Boolean {
        val first = NativeGrpcDeadlines.startup("execution starting event") {
            stream.next("gRPC code-mode execution ended before its starting event")
        }
        val started = NativeGrpcFields.message(first, "started")
        if (NativeGrpcFields.identifier(started, "execution_id") != run.execution) {
            throw NativeGrpcProtocolException(
                "gRPC code-mode execution returned ID ${NativeGrpcFields.text(started, "execution_id")} " +
                    "instead of ${run.execution}",
                invalidatesSession = true,
            )
        }
        run.cell = try {
            NativeGrpcFields.identifier(started, "cell_id")
        } catch (error: NativeGrpcProtocolException) {
            throw NativeGrpcProtocolException(error.diagnostic, invalidatesSession = true, cause = error)
        }
        return synchronized(run) {
            if (run.isFinished()) {
                false
            } else {
                executions.started(run.session, run.operation, started)
                run.accepted = true
                true
            }
        }
    }

    private suspend fun outcome(run: NativeGrpcExecutionRun, stream: NativeGrpcStream) {
        val response = NativeGrpcDeadlines.observation(run.request, "execution outcome") {
            stream.next("gRPC code-mode execution omitted its initial outcome")
        }
        if (NativeGrpcFields.optional(response, "started") != null) {
            throw NativeGrpcProtocolException("gRPC code-mode execution returned an unexpected event")
        }
        val outcome = NativeGrpcFields.message(response, "outcome")
        val value = NativeGrpcResponses.outcome(outcome)
        if (NativeGrpcFields.identifier(outcome, "cell_id") != run.cell) {
            throw NativeGrpcProtocolException(
                "gRPC code-mode execution returned cell ${NativeGrpcFields.text(
                    outcome,
                    "cell_id",
                )} instead of ${run.cell}",
                invalidatesSession = true,
            )
        }
        if (NativeGrpcFields.optional(outcome, "yielded") == null) {
            sink.settle(run.session, run.cell, NativeGrpcFields.optional(outcome, "terminated") != null)
        }
        if (run.finish()) {
            run.span.outcome(NativeGrpcResponses.performanceOutcome(outcome))
            sink.emit(NativeGrpcFrames.response(run.operation, value, initial = true))
        }
    }

    fun fail(run: NativeGrpcExecutionRun, error: Throwable) {
        synchronized(run) {
            // Only the call that ends the run decides how it ended. A session closing after the host's outcome
            // arrived, or after an abandon, finds the run already finished and its outcome already decided.
            if (run.finish()) {
                run.span.outcome("bad")
                if (!run.accepted) {
                    executions.abandon(run.operation)?.let { abandoned ->
                        scope.launch { NativeGrpcAbandonedCells.terminate(channel, sink, abandoned) }
                    }
                }
                sink.emit(
                    NativeGrpcFrames.failed(
                        run.operation,
                        NativeGrpcErrors.render(error, run.activity),
                        initial = run.accepted,
                    ),
                )
            }
        }
    }
}

/** One execute operation from its Execute request to its first outcome: what the host accepted, and whether the
 *  run has ended. */
internal class NativeGrpcExecutionRun(
    val session: NativeGrpcSession,
    val operation: Long,
    val execution: String,
    val request: DynamicMessage,
    val owner: NativeOperation?,
    val span: NativeTraceSpan,
) {
    @Volatile var abandoned = false

    @Volatile var activity = "execution"

    @Volatile var accepted = false

    @Volatile var cell = ""

    @Volatile var stream: NativeGrpcStream? = null
    private val finished = AtomicBoolean()

    fun isFinished(): Boolean = finished.get()

    fun finish(): Boolean = finished.compareAndSet(false, true)
}
