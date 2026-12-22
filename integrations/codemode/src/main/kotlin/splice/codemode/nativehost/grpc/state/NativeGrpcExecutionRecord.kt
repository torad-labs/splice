package splice.codemode.nativehost.grpc.state

import io.opentelemetry.context.Context
import kotlinx.coroutines.CompletableDeferred
import splice.codemode.nativehost.grpc.NativeGrpcSession
import java.io.IOException
import java.util.UUID

internal data class NativeGrpcExecutionRecord(
    val session: NativeGrpcSession,
    val operationId: Long,
    val executionId: String,
    val toolCallId: String,
    val enabledTools: Map<Pair<String, String>, Int>,
    val traceContext: Context = Context.current(),
) {
    var cell: String? = null
    var started: Boolean = false
    var ready: Boolean = false
    var closed: Boolean = false
    val notificationClosure = CompletableDeferred<Unit>()
}

internal data class NativeGrpcPendingCallback(val execution: Pair<String, String>, val cell: String)

internal class NativeGrpcCallbackState {
    val seenInvocations = NativeGrpcRecentIds()
    val cancelledInvocations = NativeGrpcRecentIds()
    val invocations = HashMap<String, NativeGrpcPendingCallback>()
    val notifications = HashMap<String, NativeGrpcPendingCallback>()
}

// why: Codex rust-v0.179.0 code-mode/src/grpc_session/state.rs:16 sets MAX_RECENT_CALLBACK_IDS = 4_096.
private const val NATIVE_GRPC_RECENT_IDS: Int = 4_096

/** Matches the per-session recent callback ledgers in the official gRPC client. */
internal class NativeGrpcRecentIds {
    private val values = HashSet<UUID>()
    private val order = ArrayDeque<UUID>()

    fun remember(value: UUID) {
        if (values.add(value)) {
            order.addLast(value)
            while (order.size > NATIVE_GRPC_RECENT_IDS) values.remove(order.removeFirst())
        }
    }

    fun contains(value: UUID): Boolean = value in values
    fun remove(value: UUID): Boolean = values.remove(value)
}

internal object NativeGrpcCallbackIds {
    private val hyphenated = Regex("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")
    private val simple = Regex("([0-9A-Fa-f]{8})([0-9A-Fa-f]{4})([0-9A-Fa-f]{4})([0-9A-Fa-f]{4})([0-9A-Fa-f]{12})")

    fun parse(value: String, field: String): UUID {
        val text = when {
            value.startsWith("urn:uuid:") -> value.removePrefix("urn:uuid:")
            value.startsWith('{') && value.endsWith('}') -> value.substring(1, value.length - 1)
            else -> value
        }
        require(hyphenated.matches(text) || simple.matches(text)) { "code-mode $field ID must be a UUID" }
        val canonical = simple.replace(text, "$1-$2-$3-$4-$5")
        return UUID.fromString(canonical)
    }
}

/** A protocol rejection assembled only from serde's authored diagnosis, never its input bytes. */
internal class NativeGrpcInputFailure(val diagnostic: String, cause: IllegalArgumentException? = null) :
    IOException(diagnostic, cause)
