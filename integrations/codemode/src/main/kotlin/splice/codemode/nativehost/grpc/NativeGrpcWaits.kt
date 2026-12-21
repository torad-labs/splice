package splice.codemode.nativehost.grpc

import io.grpc.StatusRuntimeException
import io.opentelemetry.context.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import splice.codemode.nativehost.NativeOperation
import splice.codemode.nativehost.grpc.state.NativeGrpcWaitRun
import splice.codemode.nativehost.grpc.state.NativeGrpcWaitSlots
import splice.codemode.nativehost.trace.NativeTracing
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One Wait per observed operation: it holds its cell's slot while the host waits, and its outcome is emitted
 *  once. Cancelling or yielding a live wait goes to [NativeGrpcWaitInterrupts]. */
internal class NativeGrpcWaits(
    private val channel: NativeGrpcChannel,
    private val scope: CoroutineScope,
    private val sink: NativeGrpcRunSink,
    private val tracing: NativeTracing = NativeTracing(),
) {
    private val active = ConcurrentHashMap<Long, NativeGrpcWaitRun>()
    private val slots = NativeGrpcWaitSlots()
    private val interrupts = NativeGrpcWaitInterrupts(channel, scope, sink, active)

    fun start(operation: Long, session: NativeGrpcSession, input: JsonObject, owner: NativeOperation?) {
        val wait = UUID.randomUUID().toString()
        val request = NativeGrpcRequests.wait(session.id, wait, input)
        val cell = NativeGrpcFields.text(request, WAIT_CELL_ID_FIELD)
        val span = tracing.start(
            "code_mode.grpc.wait",
            mapOf("wait.id" to wait, "cell.id" to cell),
            current = owner?.traceContext ?: Context.current(),
        )
        span.handoff {
            val run = NativeGrpcWaitRun(session, operation, wait, request, span)
            check(active.putIfAbsent(operation, run) == null) { "Duplicate CodeMode wait operation" }
            val job = scope.launch(span.coroutineContext, start = CoroutineStart.LAZY) { drive(run) }
            job.invokeOnCompletion { error ->
                if (error is CancellationException) span.outcomeIfUndecided("cancelled")
                span.close()
            }
            owner?.markDispatched()
            run.start(job)
        }
    }

    private suspend fun drive(run: NativeGrpcWaitRun) {
        try {
            if (!prepare(run)) {
                run.span?.outcomeIfUndecided("cancelled")
                return
            }
            val response = response(run)
            outcome(run, response)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: StatusRuntimeException) {
            run.span?.outcome("bad")
            val fatal = NativeGrpcDeadlines.invalidatesSession(error, run.session.route != null)
            completed(
                run,
                NativeGrpcFrames.failed(run.operation, NativeGrpcErrors.render(error, "wait"), preserveCell = !fatal),
            )
            if (fatal) sink.invalidate(run.session, error)
        } catch (error: NativeGrpcProtocolException) {
            run.span?.outcome("bad")
            completed(
                run,
                NativeGrpcFrames.failed(run.operation, error.diagnostic, preserveCell = !error.invalidatesSession),
            )
            if (error.invalidatesSession) sink.invalidate(run.session, error)
        } catch (error: IOException) {
            run.span?.outcome("bad")
            completed(run, NativeGrpcFrames.failed(run.operation, NativeGrpcErrors.render(error, "wait")))
            sink.invalidate(run.session, error)
        } catch (error: IllegalArgumentException) {
            run.span?.outcome("bad")
            completed(run, NativeGrpcFrames.failed(run.operation, NativeGrpcErrors.render(error, "wait")))
            sink.invalidate(run.session, error)
        } finally {
            release(run)
        }
    }

    private fun release(run: NativeGrpcWaitRun) {
        if (!run.retiring) {
            run.claim?.release()
            active.remove(run.operation, run)
        }
    }

    private suspend fun prepare(run: NativeGrpcWaitRun): Boolean {
        val claim = slots.claim(run.session, NativeGrpcFields.text(run.request, WAIT_CELL_ID_FIELD))
        val admitted = synchronized(run) {
            if (run.retiring || run.finished) {
                false
            } else {
                run.claim = claim
                true
            }
        }
        if (!admitted) {
            claim.release()
            return false
        }
        claim.acquire()
        val observing = synchronized(run) {
            if (run.retiring || run.finished) {
                false
            } else {
                run.waiting = true
                true
            }
        }
        if (observing && run.yieldRequested) scope.launch { interrupts.yieldObservation(run.operation) }
        return observing
    }

    private suspend fun response(run: NativeGrpcWaitRun): NativeGrpcReply = try {
        NativeGrpcDeadlines.observation(run.request) {
            channel.unary(NativeGrpcRequest("Wait", run.request, run.session.route, null, run.span?.traceparent))
        }
    } finally {
        synchronized(run) {
            if (!run.retiring) {
                run.waiting = false
                run.claim?.release()
            }
        }
    }

    private suspend fun outcome(run: NativeGrpcWaitRun, response: NativeGrpcReply) {
        val value = NativeGrpcResponses.wait(response)
        val live = NativeGrpcFields.optional(response.message, "live_cell")
        val outcome = live ?: NativeGrpcFields.message(response.message, "missing_cell")
        val cell = NativeGrpcFields.identifier(outcome, WAIT_CELL_ID_FIELD)
        val expected = NativeGrpcFields.text(run.request, WAIT_CELL_ID_FIELD)
        if (cell != expected) {
            throw NativeGrpcProtocolException(
                "gRPC code-mode host returned cell $cell instead of $expected",
                invalidatesSession = true,
            )
        }
        if (NativeGrpcFields.optional(outcome, "yielded") == null) {
            sink.settle(run.session, cell, NativeGrpcFields.optional(outcome, "terminated") != null)
        }
        run.span?.outcome(NativeGrpcResponses.performanceOutcome(outcome))
        completed(run, NativeGrpcFrames.response(run.operation, value))
    }

    private fun completed(run: NativeGrpcWaitRun, frame: JsonObject) {
        synchronized(run) {
            if (run.finished) return
            run.response = frame
            if (!run.retiring) {
                run.finished = true
                sink.emit(frame)
            }
        }
    }

    suspend fun cancel(operation: Long) = interrupts.cancel(operation)

    fun cancelObservation(operation: Long) = interrupts.cancelObservation(operation)

    suspend fun yieldObservation(operation: Long): Boolean = interrupts.yieldObservation(operation)

    fun failed(session: NativeGrpcSession, error: Throwable) {
        active.values.filter { it.session === session }.forEach { run ->
            synchronized(run) {
                if (!run.finished) {
                    run.finished = true
                    run.span?.outcomeIfUndecided("bad")
                    sink.emit(NativeGrpcFrames.failed(run.operation, NativeGrpcErrors.render(error, "wait")))
                }
            }
            active.remove(run.operation, run)
            run.cancel()
        }
    }
}

/** The two ways a live wait is cut short. CancelWait retires it, and retiring includes the host's acknowledgement
 *  before a replacement is released. YieldObservation asks it to answer with what it has. */
internal class NativeGrpcWaitInterrupts(
    private val channel: NativeGrpcChannel,
    private val scope: CoroutineScope,
    private val sink: NativeGrpcRunSink,
    private val active: ConcurrentHashMap<Long, NativeGrpcWaitRun>,
) {
    suspend fun cancel(operation: Long) {
        val run = beginRetirement(operation) ?: return
        finishRetirement(run)
    }

    fun cancelObservation(operation: Long) {
        val run = beginRetirement(operation) ?: return
        scope.launch { finishRetirement(run) }
    }

    private fun beginRetirement(operation: Long): NativeGrpcWaitRun? {
        val run = active[operation] ?: return null
        synchronized(run) {
            if (run.finished || run.retiring) return null
            run.retiring = true
            run.claim?.deactivate()
        }
        return run
    }

    private suspend fun finishRetirement(run: NativeGrpcWaitRun) {
        try {
            run.cancelAndJoin()
            if (run.waiting) {
                NativeGrpcDeadlines.startup("wait cancellation") {
                    channel.unary(
                        NativeGrpcRequest(
                            "CancelWait",
                            NativeGrpcWire.message(
                                "CancelWaitRequest",
                                mapOf("session_id" to run.session.id, "wait_id" to run.wait),
                            ),
                            run.session.route,
                            null,
                        ),
                    )
                }
            }
            synchronized(run) {
                if (!run.finished) {
                    run.finished = true
                    sink.emit(run.response ?: NativeGrpcFrames.failed(run.operation, "CodeMode wait cancelled"))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: StatusRuntimeException) {
            failedRetirement(run, error)
        } catch (error: NativeGrpcProtocolException) {
            failedRetirement(run, error)
        } finally {
            run.claim?.release()
            active.remove(run.operation, run)
        }
    }

    private fun failedRetirement(run: NativeGrpcWaitRun, error: Throwable) {
        sink.invalidate(
            run.session,
            NativeGrpcProtocolException(
                "failed to retire canceled gRPC code-mode wait: ${NativeGrpcErrors.render(error, "wait cancellation")}",
                invalidatesSession = true,
            ),
        )
    }

    suspend fun yieldObservation(operation: Long): Boolean {
        val run = active[operation] ?: return false
        val waiting = synchronized(run) {
            if (!run.finished) run.yieldRequested = true
            run.waiting
        }
        if (waiting) {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort {
                    try {
                        NativeGrpcDeadlines.startup("yield observation") {
                            channel.unary(
                                NativeGrpcRequest(
                                    "YieldObservation",
                                    NativeGrpcWire.message(
                                        "YieldObservationRequest",
                                        mapOf("session_id" to run.session.id, "wait_id" to run.wait),
                                    ),
                                    run.session.route,
                                    null,
                                ),
                            )
                        }
                    } catch (error: NativeGrpcProtocolException) {
                        HandledFailures.record("codemode.nativeGrpcWait.yieldProtocol", error)
                        if (error.invalidatesSession) sink.invalidate(run.session, error)
                    } catch (error: StatusRuntimeException) {
                        HandledFailures.record("codemode.nativeGrpcWait.yieldStatus", error)
                        if (NativeGrpcDeadlines.invalidatesRequest(error, run.session.route != null)) {
                            sink.invalidate(run.session, error)
                        }
                    }
                },
                "codemode.nativeGrpcWait.yield",
            )
        }
        return true
    }
}

private const val WAIT_CELL_ID_FIELD = "cell_id"
