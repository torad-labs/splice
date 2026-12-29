package splice.dialect.responses.websocket

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.dialect.responses.request.FIELD_CALL_ID
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64

/** Immutable facts needed to explain a full send, without exposing request content. */
internal data class WsSendExpectation(
    val input: List<String>,
    val generation: Long,
    val properties: String,
)

/** Keep the original array: filtering alone would silently drop non-objects and admit a wrong delta. */
internal data class WsFrameInput(val request: JsonObject) {
    val array = request[FIELD_INPUT] as? JsonArray
    val items = array?.filterIsInstance<JsonObject>().orEmpty()
}

/** One frame or commit owns the scratch. Each write drains the encoder and digest() resets SHA-256. */
internal class WsItemDigests {
    private val sha = MessageDigest.getInstance("SHA-256")
    private val wire = JsonWire.encoder(DigestOutputStream(OutputStream.nullOutputStream(), sha))

    fun digest(item: JsonElement): String {
        wire.write(item)
        return Base64.getEncoder().encodeToString(sha.digest())
    }

    fun extendsPrefix(previous: List<String>, current: List<JsonObject>): Boolean =
        current.size >= previous.size && previous.indices.all { previous[it] == digest(current[it]) }
}

/** Diagnostics share the prefix and answer checks used by the actual delta classifier. */
internal object WsFullSendDiagnostic {
    /** Why a round with a held chain sends its whole input with calls still open, or null when none are open. Code
     *  mode's own calls ([runtime]) stay open on an ordinary turn; any other [unanswered] call would be refused. */
    fun reason(runtime: List<String>, unanswered: List<String>, compaction: Boolean): String? = when {
        runtime.isNotEmpty() && !compaction ->
            "the server holds code mode's open call(s) (${runtime.joinToString(", ")}); code mode runs them " +
                "itself, so they are left open and the round sends its whole input"
        unanswered.isEmpty() -> null
        else ->
            "the server holds ${unanswered.size} unanswered tool call(s) this turn never answers " +
                "(${unanswered.joinToString(", ")}); a chained send would be refused"
    }

    /** Only a null result admits the suffix to either ordinary chaining or call closure. */
    fun prefixCode(
        expected: WsSendExpectation,
        input: WsFrameInput,
        generation: Long,
        properties: String,
        digests: WsItemDigests,
    ): String? = when {
        expected.generation != generation -> "connection_generation_changed"
        expected.properties != properties -> "request_properties_changed"
        input.array == null -> "input_missing_or_not_array"
        input.items.size != input.array.size -> "input_contains_non_object"
        !digests.extendsPrefix(expected.input, input.items) -> "input_prefix_changed"
        input.items.size == expected.input.size -> "no_new_input"
        else -> null
    }

    fun suffixCode(pendingCalls: Set<String>, delta: List<JsonObject>?): String = when {
        delta == null -> "unverified_suffix_or_server_echo"
        delta.isEmpty() -> "suffix_has_no_client_input"
        WsChainingChecks.unansweredCalls(pendingCalls, delta).isNotEmpty() -> "unanswered_tool_call"
        else -> "delta_unavailable"
    }
}

internal object WsChainingChecks {
    /** Echoing a call is not answering it; only a same-ID non-call item settles the held call. */
    fun unansweredCalls(pendingCalls: Set<String>, items: List<JsonObject>): List<String> =
        pendingCalls.filterNot { id ->
            items.any {
                JsonScalars.str(it[FIELD_CALL_ID]) == id &&
                    !JsonScalars.strOrEmpty(it[WS_FIELD_TYPE]).endsWith(CALL_SUFFIX)
            }
        }
}

private const val CALL_SUFFIX = "_call"
