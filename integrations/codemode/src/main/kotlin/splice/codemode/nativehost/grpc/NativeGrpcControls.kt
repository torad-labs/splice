package splice.codemode.nativehost.grpc

import kotlinx.serialization.json.JsonObject
import splice.codemode.nativehost.NativeOperation
import splice.codemode.nativehost.grpc.state.NativeGrpcAbandonedCells

internal class NativeGrpcControls(
    private val channel: NativeGrpcChannel,
    private val executions: NativeGrpcExecutionsRun,
    private val waits: NativeGrpcWaits,
    private val admission: NativeGrpcExecutions,
    private val sink: NativeGrpcRunSink,
) {
    private val yields = NativeGrpcYields(channel, sink)

    fun execute(operation: NativeOperation?, id: Long, session: NativeGrpcSession, input: JsonObject) {
        executions.start(id, session, input, operation)
    }

    fun wait(operation: NativeOperation?, id: Long, session: NativeGrpcSession, input: JsonObject) {
        waits.start(id, session, input, operation)
    }

    suspend fun control(type: String, operation: Long) {
        when (type) {
            "operation/observe" -> admission.ready(operation)
            "operation/cancel" -> waits.cancel(operation)
            "operation/yield" -> yield(operation)
            "operation/abandon" -> {
                executions.abandon(operation)
                admission.abandon(operation)?.let { NativeGrpcAbandonedCells.terminate(channel, sink, it) }
            }
            else -> error("Unknown CodeMode observation control")
        }
    }

    private suspend fun yield(operation: Long) {
        if (waits.yieldObservation(operation)) return
        val observing = executions.observation(operation) ?: return
        val (session, id) = observing
        yields.request(session, NativeGrpcYieldTarget("execution_id", id, "codemode.nativeGrpcControls.yield"))
    }
}
