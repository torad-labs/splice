package splice.codemode.nativehost.grpc.state

import splice.codemode.nativehost.grpc.NativeGrpcChannel
import splice.codemode.nativehost.grpc.NativeGrpcRequest
import splice.codemode.nativehost.grpc.NativeGrpcRunSink
import splice.codemode.nativehost.grpc.NativeGrpcSession
import splice.codemode.nativehost.grpc.NativeGrpcWire
import splice.core.util.Cancellables
import splice.core.util.HandledFailures

internal data class NativeGrpcAbandoned(val session: NativeGrpcSession, val cell: String?)

/** ExecutionOwnership drops local state first, then terminates a known cell without replaying its source. The host has
 *  already ended the cells of a session it lost, so nothing is sent to one. */
internal object NativeGrpcAbandonedCells {
    suspend fun terminate(channel: NativeGrpcChannel, sink: NativeGrpcRunSink, abandoned: NativeGrpcAbandoned) {
        val cell = abandoned.cell ?: return
        if (!sink.offers(abandoned.session)) return
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort {
                channel.unary(
                    NativeGrpcRequest(
                        "Terminate",
                        NativeGrpcWire.message(
                            "TerminateRequest",
                            mapOf("session_id" to abandoned.session.id, "cell_id" to cell),
                        ),
                        abandoned.session.route,
                    ),
                )
            },
            "codemode.nativeGrpcAbandonedCells.terminate",
        )
    }
}
