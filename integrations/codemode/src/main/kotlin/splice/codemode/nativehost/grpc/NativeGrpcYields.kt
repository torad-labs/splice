package splice.codemode.nativehost.grpc

import io.grpc.StatusRuntimeException
import splice.core.util.Cancellables
import splice.core.util.HandledFailures

/** Asks the host to end an observation early. The official client treats YieldObservation as best effort: a refusal
 *  is recorded under [NativeGrpcYieldTarget.tag] and the ordinary observation stays live, unless the session is
 *  gone. */
internal class NativeGrpcYields(private val channel: NativeGrpcChannel, private val sink: NativeGrpcRunSink) {
    suspend fun request(session: NativeGrpcSession, target: NativeGrpcYieldTarget) {
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort {
                try {
                    send(session, target)
                } catch (error: NativeGrpcProtocolException) {
                    HandledFailures.record("${target.tag}Protocol", error)
                    if (error.invalidatesSession) sink.invalidate(session, error)
                } catch (error: StatusRuntimeException) {
                    HandledFailures.record("${target.tag}Status", error)
                    if (NativeGrpcDeadlines.invalidatesRequest(error, session.route != null)) {
                        sink.invalidate(session, error)
                    }
                }
            },
            target.tag,
        )
    }

    private suspend fun send(session: NativeGrpcSession, target: NativeGrpcYieldTarget) {
        NativeGrpcDeadlines.startup("yield observation") {
            channel.unary(
                NativeGrpcRequest(
                    "YieldObservation",
                    NativeGrpcWire.message(
                        "YieldObservationRequest",
                        mapOf("session_id" to session.id, target.field to target.id),
                    ),
                    session.route,
                    null,
                ),
            )
        }
    }
}

/** What is observed: the request [field] naming it, its [id], and the diagnostics [tag] of the one who asks. */
internal data class NativeGrpcYieldTarget(val field: String, val id: String, val tag: String)
