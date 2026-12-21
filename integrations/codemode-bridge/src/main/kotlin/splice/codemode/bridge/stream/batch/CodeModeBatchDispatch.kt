package splice.codemode.bridge.stream.batch

import splice.codemode.bridge.CodeModeClientStart
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeRegistry

/** Explicit unstarted receipts are the only queued sources this owner is allowed to dispatch after restart. */
internal class CodeModeBatchDispatch(private val registry: CodexCodeModeRegistry) {
    fun start(record: CodeModeRecord, client: CodeModeClientStart?): Boolean {
        val batch = record.nativeBatch
        check(batch == null || batch.ordinal == 0 || record.sourceState?.itemComplete == true) {
            "queued source did not complete"
        }
        val acknowledged = client?.takeIf { batch != null && batch.ordinal > 0 }
        if (!registry.startup.claim(record, acknowledged)) {
            registry.lose(record, "code-mode runtime stopped during startup; source was not rerun")
            return false
        }
        return true
    }

    fun next(record: CodeModeRecord): CodeModeRecord? {
        val batch = record.nativeBatch ?: return null
        val records = registry.recordsFor(record.key)
        CodeModeBatchLinks.link(records)
        val owner = checkNotNull(record.live.nativeBatchOwner) { "native response owner is unavailable" }
        val members = owner.live.nativeBatchMembers
        check(members.size == owner.nativeBatch?.size) { "native response queue is incomplete" }
        check(members.map { it.nativeBatch?.ordinal } == members.indices.toList()) { "native item order is invalid" }
        return members.firstOrNull { CodeModeBatchLinks.pending(it) && it.nativeBatch?.ordinal != batch.ordinal }
    }

    fun settle(record: CodeModeRecord) {
        val owner = record.live.nativeBatchOwner ?: return
        val members = owner.live.nativeBatchMembers
        check(members.all { it.phase == CodeModePhase.COMPLETED }) { "native response still owns an unfinished item" }
        members.forEach { member ->
            registry.changes.save(member) {
                it.update {
                    val settled = checkNotNull(nativeBatch).copy(settled = true)
                    copy(nativeBatch = settled, dispatch = dispatch?.finished(settled))
                }
            }
        }
    }
}
