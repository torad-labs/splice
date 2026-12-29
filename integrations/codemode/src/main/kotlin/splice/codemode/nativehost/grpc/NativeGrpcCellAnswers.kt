package splice.codemode.nativehost.grpc

import com.google.protobuf.DynamicMessage
import kotlinx.serialization.json.JsonObject

/** The host's answer about one cell, to a Wait or a Terminate: [value] is what the caller reads, [outcome] how the
 *  cell stands. */
internal data class NativeGrpcCellAnswer(val value: JsonObject, val outcome: DynamicMessage)

/** Reads such an answer. One that names another cell has contradicted ownership and ends the session; one that ends
 *  the cell settles its notifications before anyone reads it. */
internal class NativeGrpcCellAnswers(private val sink: NativeGrpcRunSink) {
    suspend fun settled(session: NativeGrpcSession, expected: String, reply: NativeGrpcReply): NativeGrpcCellAnswer {
        val value = NativeGrpcResponses.wait(reply)
        val outcome = NativeGrpcFields.optional(reply.message, "live_cell")
            ?: NativeGrpcFields.message(reply.message, "missing_cell")
        val cell = NativeGrpcFields.identifier(outcome, "cell_id")
        if (cell != expected) {
            throw NativeGrpcProtocolException(
                "gRPC code-mode host returned cell $cell instead of $expected",
                invalidatesSession = true,
            )
        }
        if (NativeGrpcFields.optional(outcome, "yielded") == null) {
            sink.settle(session, cell, NativeGrpcFields.optional(outcome, "terminated") != null)
        }
        return NativeGrpcCellAnswer(value, outcome)
    }
}
