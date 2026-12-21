package splice.codemode.nativehost.grpc

import com.google.protobuf.DynamicMessage
import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

internal const val NATIVE_GRPC_ROUTE_HEADER: String = "x-code-mode-route"
internal const val NATIVE_GRPC_BUFFERED_HEADER: String = "codex-code-mode-result-buffered-for-ns"

// why: Codex rust-v0.164.0 code-mode-protocol/src/grpc/mod.rs:9 sets MAX_IDENTIFIER_BYTES = 256, and
// code-mode/src/grpc_session/mod.rs:129 refuses a route token longer than 256 bytes.
internal const val NATIVE_GRPC_MAX_IDENTIFIER_BYTES: Int = 256

internal data class NativeGrpcRequest(
    val method: String,
    val message: DynamicMessage,
    val route: String? = null,
    val timeoutMillis: Long? = 60_000,
    val traceparent: String? = null,
)

internal data class NativeGrpcReply(
    val message: DynamicMessage,
    val headers: Metadata,
    val trailers: Metadata,
)

internal interface NativeGrpcListener {
    fun onHeaders(headers: Metadata): Unit = Unit
    fun onMessage(message: DynamicMessage)
    fun onClose(status: Status, trailers: Metadata)
}

internal class NativeGrpcCall(private val call: ClientCall<DynamicMessage, DynamicMessage>) {
    fun cancel(reason: String) {
        call.cancel(reason, null)
    }
}

/** Independent response stream; dropping it retires this RPC without closing the session lease. */
internal class NativeGrpcStream(
    channel: NativeGrpcChannel,
    request: NativeGrpcRequest,
) : NativeGrpcListener, AutoCloseable {
    private val messages = Channel<DynamicMessage>(Channel.UNLIMITED)
    private val headers = CompletableDeferred<Unit>()
    private val call = channel.stream(request, this)

    override fun onHeaders(headers: Metadata) {
        this.headers.complete(Unit)
    }

    override fun onMessage(message: DynamicMessage) {
        messages.trySend(message)
    }

    override fun onClose(status: Status, trailers: Metadata) {
        val failure = if (status.isOk) null else StatusRuntimeException(status, trailers)
        if (failure == null) headers.complete(Unit) else headers.completeExceptionally(failure)
        messages.close(failure)
    }

    suspend fun opened(): Unit = headers.await()

    suspend fun next(endedDiagnostic: String): DynamicMessage {
        val received = messages.receiveCatching()
        return received.getOrNull() ?: throw (
            received.exceptionOrNull() ?: NativeGrpcProtocolException(
                endedDiagnostic,
            )
            )
    }

    override fun close() {
        call.cancel("CodeMode observation retired")
        headers.cancel()
        messages.cancel()
    }
}
