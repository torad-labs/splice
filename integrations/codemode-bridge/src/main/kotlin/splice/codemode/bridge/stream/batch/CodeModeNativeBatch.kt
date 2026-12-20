package splice.codemode.bridge.stream.batch

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodeModeDispatchStage
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord

/** Durable executable item identities and a response owner; no runtime continuation is serialized. */
@Serializable
internal data class CodeModeNativeBatch(
    val ownerId: String,
    val ordinal: Int,
    val dispatched: Boolean = false,
    val size: Int = 1,
    val settled: Boolean = false,
    val items: List<JsonObject>? = null,
)

/** Reconstructed references only. Independent queued records retain the original sealed source on disk. */
internal object CodeModeBatchLinks {
    fun link(records: List<CodeModeRecord>) {
        records.filter { it.nativeBatch != null }.groupBy { it.nativeBatch?.ownerId }.values.forEach { members ->
            val ordered = members.sortedBy { it.nativeBatch?.ordinal }
            val owner = ordered.firstOrNull { it.id == it.nativeBatch?.ownerId }
            ordered.forEach { it.live.nativeBatchOwner = owner }
            if (owner != null) owner.live.nativeBatchMembers = ordered
        }
    }

    fun multiple(record: CodeModeRecord): Boolean =
        (record.live.nativeBatchOwner ?: record).nativeBatch?.size?.let { it > 1 } == true

    fun accepted(record: CodeModeRecord): Boolean =
        record.dispatchStarted || record.sourceState?.itemComplete != false ||
            record.issued.isNotEmpty() || record.results.isNotEmpty()

    fun pending(record: CodeModeRecord): Boolean = record.nativeBatch?.dispatched == false &&
        record.state.dispatch?.stage == CodeModeDispatchStage.PREPARED

    fun retained(record: CodeModeRecord): Boolean {
        val members = record.live.nativeBatchOwner?.live?.nativeBatchMembers.orEmpty().ifEmpty { listOf(record) }
        return members.any {
            it.phase == CodeModePhase.ACTIVE || it.phase == CodeModePhase.STARTING
        }
    }
}
