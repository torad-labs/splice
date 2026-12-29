package splice.codemode.bridge.state.interrupt

import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.state.CodeModeRecordChanges
import splice.codemode.bridge.state.CodeModeRegistryAccess
import kotlin.concurrent.withLock

/** Retires addressed executions while their exact accepted/issued callback identities remain durable. */
internal class CodeModeInterruptedRecords(
    private val access: CodeModeRegistryAccess,
    private val records: List<CodeModeRecord>,
    private val changes: CodeModeRecordChanges,
) {
    fun interrupt(conversation: String, cellIds: Set<String>) {
        val candidates = access.monitor.withLock { records.filter { addressed(it, conversation, cellIds) } }
        candidates.forEach { record ->
            access.withKey(record.key) {
                // The record may have left, moved or finished while its key was awaited.
                val current = record in records && addressed(record, conversation, cellIds)
                if (current && record.phase == CodeModePhase.ACTIVE) {
                    changes.lose(
                        record,
                        "code-mode cell interrupted by explicit user request; source was not rerun",
                        null,
                    )
                }
            }
        }
    }

    private fun addressed(record: CodeModeRecord, conversation: String, cellIds: Set<String>): Boolean =
        record.conversationId == conversation && record.nativeCellId in cellIds
}
