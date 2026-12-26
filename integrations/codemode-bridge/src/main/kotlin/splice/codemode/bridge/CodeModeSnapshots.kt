// NEW: defines the durable form of code mode's state: the persisted file, record and expiry snapshots, and results.
package splice.codemode.bridge

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.state.CodeModeRecordRestorer
import splice.codemode.bridge.state.CodeModeReplayAnchors
import splice.codemode.bridge.stream.CodeModeFunctionOutput
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.codemode.bridge.stream.batch.CodeModeNativeBatch
import splice.core.memory.HeapLease
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeResultDisposition
import splice.upstream.codemode.CodeModeResultOrigin

@Serializable
internal data class CodeModePersistedState(
    val version: Int = 1,
    val records: List<CodeModeRecordSnapshot> = emptyList(),
    val expired: List<CodeModeExpiredSnapshot> = emptyList(),
)

@Serializable
internal data class CodeModeExpiredSnapshot(
    val key: String,
    val lastDigest: String,
    val resultIds: Set<String>,
    val expiredAt: Long,
) {
    @Transient var heapLease: HeapLease? = null
}

/** Runtime-only accounting for a durable snapshot: its encoded sizes and the heap charge it shares with the
 *  live record it was taken from. Never serialized and never part of a snapshot's value equality. */
internal class CodeModeSnapshotLive {
    /** Encoded UTF-8 size of the snapshot's serialized form, measured by the store. */
    @Volatile var retainedBytes: Long? = null

    /** Encoded bytes of each field, so an unchanged field is never re-encoded. */
    var encodedFieldBytes: Map<String, Long>? = null

    /** The heap lease this snapshot holds a share of. */
    var heapLease: HeapLease? = null
}

@Serializable
internal enum class CodeModeDispatchStage {
    @SerialName("prepared")
    PREPARED,

    @SerialName("dispatched")
    DISPATCHED,

    @SerialName("accepted")
    ACCEPTED,

    @SerialName("delivered")
    DELIVERED,

    @SerialName("settled")
    SETTLED,

    @SerialName("unknown")
    UNKNOWN,
}

/** Dispatch is forced before crossing the worker boundary. No receipt after restart is not proof of failure. */
@Serializable
internal data class CodeModeDispatch(
    val effectId: String,
    val stage: CodeModeDispatchStage,
) {
    fun interrupted(): CodeModeDispatch =
        if (stage == CodeModeDispatchStage.DISPATCHED) copy(stage = CodeModeDispatchStage.UNKNOWN) else this

    fun delivered(): CodeModeDispatch =
        if (stage == CodeModeDispatchStage.ACCEPTED) copy(stage = CodeModeDispatchStage.DELIVERED) else this

    fun finished(batch: CodeModeNativeBatch?): CodeModeDispatch = when {
        stage == CodeModeDispatchStage.UNKNOWN -> this
        batch?.settled == false -> copy(stage = CodeModeDispatchStage.DELIVERED)
        else -> copy(stage = CodeModeDispatchStage.SETTLED)
    }
}

@Serializable
internal data class CodeModeRecordSnapshot(
    val id: String,
    val key: String,
    val outer: JsonObject,
    val outerCallId: String,
    val source: String,
    val phase: CodeModePhase,
    val pending: List<CodeModePending>,
    val results: Map<String, CodeModeResultSnapshot>,
    val output: String?,
    val error: String?,
    val totalCalls: Int,
    val rounds: Int,
    val updatedAt: Long,
    val lastDigest: String,
    val baselineInputCount: Int = 0,
    val baselineInputDigest: String = "",
    val metadataVersion: Int = 0,
    val baselineLogicalCount: Int = 0,
    val baselineLogicalDigest: String = "",
    val nativeSegments: List<CodeModeNativeSegment> = emptyList(),
    val continuity: List<JsonElement> = emptyList(),
    val continuityReplay: List<CodeModeNativeSegment> = emptyList(),
    val completionError: String? = null,
    val issued: List<CodeModeIssuedStep> = emptyList(),
    val sessionId: String? = null,

    /** Optional hashed session/conversation identity; older snapshots remain independent keys. */
    val conversationId: String? = null,
    val nativeBaseId: String? = null,
    val postedOn: Long? = null,
    val nativeCellId: String? = null,
    val nativeCompleted: Boolean = false,
    val dispatchStarted: Boolean = false,
    val nativeBatch: CodeModeNativeBatch? = null,
    val deliveredOnly: List<JsonElement> = emptyList(),
    val nativeOutput: JsonElement? = null,
    val nativeNotifications: List<JsonElement> = emptyList(),
    val replayAnchors: CodeModeReplayAnchors? = null,
    val sourceState: CodeModeSourceState? = null,

    /** Verified model items after the sealed exec, before its runtime output. Older journals have none. */
    val nativeAfterExec: List<JsonElement>? = null,
    val revision: Long = 0,
    val dispatch: CodeModeDispatch? = null,
) {
    /** Heap charges and encoded sizes belong to this live snapshot, never to the durable value. */
    @Transient internal val live: CodeModeSnapshotLive = CodeModeSnapshotLive()

    val retainedBytes: Long? get() = live.retainedBytes

    val encodedFieldBytes: Map<String, Long>? get() = live.encodedFieldBytes

    val heapLease: HeapLease? get() = live.heapLease

    fun restore(): CodeModeRecord = CodeModeRecordRestorer().restore(this)
}

/** [media]: V4-179, see [CodeModeAccepted.media]. A v3 file has no such key: it decodes to null,
 *  which is exactly "legacy, not captured" — no metadata-version bump, no invalidated records. */
@Serializable
internal data class CodeModeResultSnapshot(
    val output: String,
    val isError: Boolean,
    val media: List<JsonElement>? = null,
    /** Optional v1 exact-wire item hash; absent legacy data never invents the client's original text. */
    val clientOutputDigest: String? = null,
    /** Null is the original rejection contract; new ordinary tool output records its value disposition. */
    val disposition: String? = null,
    val origin: String? = null,
    val payload: JsonElement? = null,
) {
    fun restore(id: String): CodeModeAcceptedResult =
        CodeModeAcceptedResult(
            CodeModeResult(
                id,
                output,
                isError,
                payload,
                disposition?.let(CodeModeResultDisposition::valueOf) ?: CodeModeResultDisposition.REJECT,
                origin?.let(CodeModeResultOrigin::valueOf) ?: CodeModeResultOrigin.GENERIC,
            ),
            media?.map(CodeModeFunctionOutput::replay),
            clientOutputDigest,
        )
}
