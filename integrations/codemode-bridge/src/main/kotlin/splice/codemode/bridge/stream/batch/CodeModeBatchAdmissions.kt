package splice.codemode.bridge.stream.batch

import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodeModeContinuity
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.state.CodeModeWeight
import splice.codemode.bridge.stream.CodeModeStreamAdmission
import splice.codemode.bridge.stream.source.CodeModeItemPrefix
import splice.codemode.bridge.stream.source.CodeModeItemSeal
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome

/** Every queued item has a durable unstarted proof before its source cursor can become executable. */
internal class CodeModeBatchAdmissions(
    private val registry: CodexCodeModeRegistry,
    admission: CodeModeStreamAdmission,
) : CodeModeStreamAdmission, CodeModeItemSeal {
    private var admission: CodeModeStreamAdmission? = admission
    private val publication = CodeModeBatchPublication(registry)
    private val records = mutableListOf<CodeModeRecord>()
    private val started = mutableListOf<CodeModeRecord>()
    private var captured: List<JsonObject> = emptyList()

    /** The owner's record holds response items that no save has written yet. */
    private var staged = false

    override fun admit(call: GatewayCustomCall): CodeModeRecord {
        check(started.none { it.origin.outerCallId == call.callId }) { "duplicate code-mode item identity" }
        return checkNotNull(admission) { "response admission already ended" }.admit(call).also { started += it }
    }

    override fun seal(
        record: CodeModeRecord,
        call: GatewayCustomCall,
        continuity: CodeModeContinuity?,
        snapshot: TurnOutcome.Success?,
    ): Boolean {
        check(record !in records) { "duplicate completed code-mode item" }
        val next = records + record
        val items = snapshot?.let(::modelItems) ?: (captured + call.raw)
        check(items.take(captured.size) == captured) { "model response batch changed its completed prefix" }
        if (!publication.publish(next, record, call, continuity, items)) {
            // The source was already disposed under its key: leave the batch untouched for the capture to close.
            return false
        }
        records += record
        captured = items
        staged = false
        CodeModeBatchLinks.link(records)
        return true
    }

    fun release() {
        admission = null
        started.clear()
        records.clear()
        staged = false
    }

    /** Stages the response so far in memory, as its receipts are: a save writes every item again, so one per item
     *  would grow the journal with the square of the response. [flush] writes it once, at a cutoff or the terminal. */
    fun capture(outcome: TurnOutcome.Success) {
        val items = modelItems(outcome)
        check(items.take(captured.size) == captured) { "model response batch changed its completed prefix" }
        captured = items
        val owner = records.firstOrNull() ?: return
        val before = owner.nativeBatch?.items.orEmpty()
        if (items == before) return
        check(items.take(before.size) == before) { "model response batch changed its completed prefix" }
        val growth = items.drop(before.size).sumOf(CodeModeWeight.STORED::json)
        registry.changes.edit(owner, growthBytes = growth) {
            it.update { copy(nativeBatch = checkNotNull(nativeBatch).copy(items = items)) }
        }
        staged = true
    }

    fun flush() {
        if (!staged) return
        registry.changes.save(records.first()) {}
        staged = false
    }

    private fun modelItems(outcome: TurnOutcome.Success): List<JsonObject> = CodeModeItemPrefix.items(outcome)
}
