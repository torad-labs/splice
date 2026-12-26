// NEW: immutable per-key save preparation runs under the registry's lock before serialization or I/O.
package splice.codemode.bridge.state.save

import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModePersistedState
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.state.CodeModeKeptState
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.collection.CodeModeRecordKeys
import splice.core.memory.HeapLease

/** A failed purge forces the complete current conversation, including when its changed record detached. */
internal class CodeModeSaveSnapshots(
    private val kept: Map<String, CodeModeKeptState>,
    private val uncertain: Set<String>,
    private val capacity: CodeModeSaveHeap,
) {
    /** [sources] pairs every snapshot with the live record it was taken from, so the snapshot shares its charge. */
    class Prepared(
        val key: String,
        val conversation: CodeModePersistedState?,
        private val peak: HeapLease,
        val cells: List<PreparedCell> = emptyList(),
        val nativeRoots: List<PreparedCell> = emptyList(),
        val sources: List<PreparedCell> = cells,
    ) : AutoCloseable {
        override fun close() {
            peak.close()
        }
    }

    data class PreparedCell(val record: CodeModeRecord, val snapshot: CodeModeRecordSnapshot) {
        val rootChanged: Boolean get() = record.nativeBaseId != snapshot.nativeBaseId
    }

    fun prepare(
        key: String,
        records: List<CodeModeRecord>,
        expired: List<CodeModeExpiredSnapshot>,
        changedRecord: CodeModeRecord?,
    ): Prepared? {
        val indexed = kept[key]
        val cellsOnly = canPrepareCells(changedRecord, records, indexed)
        val peak = if (cellsOnly) {
            capacity.cells(checkNotNull(changedRecord), checkNotNull(indexed))
        } else {
            capacity.snapshot(records, expired, key, indexed)
        }
        var handedOff = false
        return try {
            val item = if (cellsOnly) {
                prepareCells(key, checkNotNull(indexed), checkNotNull(changedRecord), peak)
            } else {
                prepareConversation(key, records, expired, indexed, peak)
            }
            if (item != null) {
                capacity.retain(item, peak)
                handedOff = true
            }
            item
        } finally {
            if (!handedOff) peak.close()
        }
    }

    private fun prepareConversation(
        key: String,
        records: List<CodeModeRecord>,
        expired: List<CodeModeExpiredSnapshot>,
        indexed: CodeModeKeptState?,
        peak: HeapLease,
    ): Prepared? {
        val prior = indexed?.snapshot()
        val live = CodeModeRecordKeys.of(records, key)
        val retained = live.map { it.id }.toSet()
        val snapshots = live.map { record ->
            record.live.saveGeneration++
            PreparedCell(record, CodeModeNativeChain.snapshot(record, retained))
        }
        val nextRecords = snapshots.map { it.snapshot }
        val roots = snapshots.filter(PreparedCell::rootChanged)
        val before = prior?.records.orEmpty().associateBy(CodeModeRecordSnapshot::id)
        nextRecords.forEach { snapshot ->
            val old = before[snapshot.id]
            if (CodeModeStateJournal.same(snapshot, old)) snapshot.live.retainedBytes = old?.retainedBytes
        }
        val markers = expired.filter { it.key == key }
        val next = CodeModePersistedState(records = nextRecords, expired = markers)
            .takeUnless { it.records.isEmpty() && it.expired.isEmpty() }
        val changed = key in uncertain || next != prior
        if (!changed) return null
        return delta(key, indexed, next, snapshots, peak)
            ?: Prepared(key, next, peak, nativeRoots = roots, sources = snapshots)
    }

    /** Flush all live fields without checkpointing a large journal for a timestamp or late source completion. */
    private fun delta(
        key: String,
        indexed: CodeModeKeptState?,
        next: CodeModePersistedState?,
        snapshots: List<PreparedCell>,
        peak: HeapLease,
    ): Prepared? {
        val prior = indexed?.snapshot() ?: return null
        if (key in uncertain || next == null) return null
        val sameMetadata = next.expired == prior.expired && next.version == prior.version
        val sameMembers = next.records.map { it.id } == indexed.records.keys.toList() && sameMetadata
        val unchangedRoots = snapshots.none(PreparedCell::rootChanged)
        val deltaOnly = sameMembers && unchangedRoots
        val cells = snapshots.filterNot { CodeModeStateJournal.same(it.snapshot, indexed.records[it.record.id]) }
        return if (deltaOnly && cells.isNotEmpty()) {
            Prepared(key, null, peak, cells = cells, sources = snapshots)
        } else {
            null
        }
    }

    private fun canPrepareCells(
        record: CodeModeRecord?,
        records: List<CodeModeRecord>,
        indexed: CodeModeKeptState?,
    ): Boolean {
        if (record == null || indexed == null) return false
        if (record.key in uncertain) return false
        return record in records && indexed.dirty.values.all { it in records }
    }

    private fun prepareCells(
        key: String,
        indexed: CodeModeKeptState,
        record: CodeModeRecord,
        peak: HeapLease,
    ): Prepared? {
        indexed.dirty[record.id] = record
        val cells = indexed.dirty.values.map { live ->
            live.live.saveGeneration++
            PreparedCell(live, live.snapshot())
        }.filterNot { CodeModeStateJournal.same(it.snapshot, indexed.records[it.snapshot.id]) }
        if (cells.isEmpty()) {
            indexed.dirty.clear()
            return null
        }
        return Prepared(key, null, peak, cells)
    }
}
