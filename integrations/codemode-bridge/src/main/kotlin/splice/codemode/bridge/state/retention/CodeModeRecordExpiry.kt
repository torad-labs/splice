package splice.codemode.bridge.state.retention

import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.state.CodeModeCellProtection
import splice.codemode.bridge.state.CodeModeCellRetention
import splice.codemode.bridge.state.CodeModeExpiredHistory
import splice.codemode.bridge.state.CodeModeSessionEnd
import splice.codemode.bridge.state.collection.CodeModeRecordKeys
import splice.upstream.codemode.CodeModeCell

/** Execution snapshots may expire; session-owned native cells remain protected by explicit client liveness. */
internal class CodeModeRecordExpiry(
    private val config: CodeModeBridgeConfig,
    private val records: MutableList<CodeModeRecord>,
    private val cells: MutableMap<String, CodeModeCell>,
    private val admissions: Map<String, Long>,
    private val history: CodeModeExpiredHistory,
    private val closeSession: CodeModeSessionEnd,
    private val retainedCells: CodeModeCellRetention,
) {
    fun expire(key: String?): Boolean {
        val cutoff = config.clock.millis() - config.retention.ttl.inWholeMilliseconds
        // A query prepares its own conversation; do not group and inspect every other session
        // while holding the shared registry lock. The timer supplies each other key separately.
        val candidates = if (key == null) records else CodeModeRecordKeys.of(records, key)
        val lastUse = candidates.groupBy(CodeModeRecord::key)
            .mapValues { (_, kept) -> kept.maxOf { it.progress.updatedAt } }
        // A script still starting has no cell yet, and expiring its record would refuse the cell when it comes.
        val protected = candidates.filter {
            it.id in admissions || retainedCells.running(it, CodeModeCellProtection.SESSION_OWNED)
        }.map(CodeModeRecord::key).toSet()
        val stale = candidates.filter {
            it.key !in protected && lastUse.getValue(it.key) < cutoff
        }
        if (stale.isEmpty()) return false
        stale.forEach { record ->
            record.endSource()
            cells.remove(record.id)?.close()
            history.remember(record, config.clock.millis())
        }
        records.removeAll(stale.toSet())
        stale.map(CodeModeRecord::key).distinct().forEach(closeSession::invoke)
        return true
    }
}
