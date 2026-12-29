package splice.codemode.bridge.stream.batch

import splice.codemode.bridge.CodeModeContinuity
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.CodeModeHeap
import splice.codemode.bridge.state.CodeModeRecordChange
import splice.core.turn.GatewayCustomCall
import splice.core.util.HandledFailures

/** The durable append contains the new source, both membership links and the exact prepared model prefix together. */
internal class CodeModeBatchPublication(private val registry: CodexCodeModeRegistry) {
    fun publish(
        records: List<CodeModeRecord>,
        record: CodeModeRecord,
        call: GatewayCustomCall,
        continuity: CodeModeContinuity?,
        items: List<kotlinx.serialization.json.JsonObject>,
    ): Boolean {
        val owner = records.first()
        val ownerGrowth = (
            CodeModeBatchWeight.bytes(
                CodeModeNativeBatch(owner.id, 0, size = records.size, items = items),
            ) - CodeModeBatchWeight.bytes(owner.nativeBatch)
            ).coerceAtLeast(0L)
        var before: CodeModeBatchUndo? = null
        try {
            registry.changes.save(
                owner,
                undo = CodeModeRecordChange { before?.restore() },
                growthBytes = ownerGrowth,
                wholeKey = true,
            ) {
                val nextOwner = (owner.nativeBatch ?: CodeModeNativeBatch(owner.id, 0)).copy(
                    dispatched = dispatched(owner),
                    size = records.size,
                    settled = false,
                    items = items,
                )
                val nextMember = CodeModeNativeBatch(owner.id, records.lastIndex, dispatched = dispatched(record))
                if (owner !== record) CodeModeHeap.grow(record, growth(nextMember, record.nativeBatch))
                before = CodeModeBatchUndo(owner, record)
                if (!registry.source.seal(record, call, continuity, persist = false)) throw SourceAdmissionDeclined
                publishBatch(owner, nextOwner)
                if (owner !== record) publishBatch(record, nextMember)
            }
        } catch (failure: SourceAdmissionDeclined) {
            // Nothing was staged, and the key is free again: whatever another owner wrote since stays.
            HandledFailures.record("codex.batch_publication.admission_declined", failure)
            return false
        }
        return true
    }

    private fun publishBatch(record: CodeModeRecord, batch: CodeModeNativeBatch) {
        record.update {
            copy(nativeBatch = batch, phase = if (batch.dispatched) phase else CodeModePhase.STARTING)
        }
    }

    private fun growth(next: CodeModeNativeBatch, prior: CodeModeNativeBatch?): Long =
        (CodeModeBatchWeight.bytes(next) - CodeModeBatchWeight.bytes(prior)).coerceAtLeast(0L)

    private fun dispatched(record: CodeModeRecord): Boolean =
        record.dispatchStarted || record.nativeBatch?.dispatched == true
}

/** Ownership can end between a terminal's early checks and this keyed publish: declining then is disposal,
 *  never an internal failure, so the capture closes its cell without rerunning the source. */
private object SourceAdmissionDeclined : IllegalStateException("source admission is unavailable")

/** An unsuccessful append cannot publish live membership or an uncommitted executable seal. */
private class CodeModeBatchUndo(private val owner: CodeModeRecord, private val record: CodeModeRecord) {
    private val ownerBefore = owner.state
    private val member = record.state

    fun restore() {
        owner.update { ownerBefore }
        if (record !== owner) record.update { member }
    }
}
