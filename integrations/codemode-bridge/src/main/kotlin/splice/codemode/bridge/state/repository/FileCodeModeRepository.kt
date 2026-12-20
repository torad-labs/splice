// NEW: W3-SQLite trial — file-repository adapter behind the immutable repository contract; production's
// existing CodexCodeModeStore and CodeModeHistoryStorage remain the default path and are unchanged.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeStore
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import splice.codemode.bridge.history.durable.CodeModeHistoryDeltas
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.history.durable.CodeModeHistoryStorage
import splice.codemode.bridge.state.CodeModeRecordRestorer
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.codemode.bridge.state.kept.CodeModeStoreArtifacts
import splice.core.memory.HeapReservations
import splice.core.perf.InputDigest
import splice.core.util.LogSink
import splice.upstream.memory.JvmHeap

internal class FileCodeModeRepository(
    override val location: CodeModeStateLocation,
    private val json: Json,
    private val log: LogSink,
    heap: HeapReservations = JvmHeap.budget,
) : CodeModeDurableRepository {
    private val store = CodexCodeModeStore(location, json, log, heap = heap)
    private val history = CodeModeHistoryStorage(location, json, FILE_HISTORY_MAX_BYTES, heap, log)
    private val revisions = mutableMapOf<String, Long>()
    private val historyRevisions = mutableMapOf<String, Long>()
    private val execution = mutableMapOf<String, ExecutionState>()
    private val artifacts = CodeModeStoreArtifacts()
    private var loaded = false

    override val ownerGeneration: Long = FILE_OWNER_GENERATION

    override fun load(maxBytes: Long): CodeModeRepositorySnapshot {
        val state = store.load(maxBytes)
        loaded = true
        val records = state.records.groupBy(CodeModeRecordSnapshot::key)
        val expired = state.expired.groupBy(CodeModeExpiredSnapshot::key)
        execution.clear()
        (records.keys + expired.keys).forEach { key ->
            execution[key] = ExecutionState(records[key].orEmpty(), expired[key].orEmpty())
        }
        return CodeModeRepositorySnapshot(
            state.records,
            state.expired,
            revisions.toMap(),
            historyRevisions.toMap(),
        )
    }

    override fun save(
        key: String,
        expectedRevision: Long,
        records: List<CodeModeRecordSnapshot>,
        expired: List<CodeModeExpiredSnapshot>,
    ): CodeModeRepositoryWrite {
        ensureLoaded()
        require(records.all { it.key == key } && expired.all { it.key == key }) {
            "file execution rows do not belong to conversation"
        }
        val current = revisions[key] ?: 0L
        if (current != expectedRevision) return CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, current)
        val markers = expired.filter { it.key == key }
        store.save(records.map(::row), markers, dirtyKeys = setOf(key))
        revisions[key] = current + 1L
        execution[key] = ExecutionState(records, markers)
        return CodeModeRepositoryWrite.Committed(current + 1L)
    }

    override fun readHistory(key: String): CodeModeHistoryState? {
        val state = history.read(key)
        historyRevisions[key] = state?.revision ?: 0L
        return state
    }

    override fun appendHistory(
        key: String,
        expectedRevision: Long,
        prepared: CodeModeHistoryPrepared,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite {
        require(prepared.delta.key == key) { "file history delta does not belong to conversation" }
        val current = historyRevisions[key] ?: readHistory(key)?.revision ?: 0L
        if (current != expectedRevision) return CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, current)
        history.write(prepared, state)
        historyRevisions[key] = prepared.delta.revision
        return CodeModeRepositoryWrite.Committed(prepared.delta.revision)
    }

    override fun replaceHistory(
        key: String,
        deltas: List<CodeModeHistoryDelta>,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite {
        require(state.key == key && deltas.all { it.key == key }) {
            "file history replacement does not belong to conversation"
        }
        history.removeConversation(key)
        var base: CodeModeLedgerEntry? = null
        var posts = emptyList<CodeModeLedgerEntry>()
        var memoryBytes = 0L
        for (delta in deltas.sortedBy(CodeModeHistoryDelta::revision)) {
            val entry = CodeModeHistoryDeltas.apply(delta, base)
            val prepared = CodeModeHistoryPrepared(delta, entry)
            val nextMemory = memoryBytes + CodeModeHistoryDeltas.weight(delta)
            val nextState = CodeModeHistoryState(
                key,
                listOf(entry) + posts,
                delta.nextId,
                revision = delta.revision,
                memoryBytes = nextMemory,
            )
            history.write(prepared, nextState)
            base = entry
            posts = listOf(entry) + posts
            memoryBytes = nextMemory
        }
        historyRevisions[key] = deltas.maxOfOrNull(CodeModeHistoryDelta::revision) ?: 0L
        return CodeModeRepositoryWrite.Committed(state.revision)
    }

    override fun removeHistory(key: String): Boolean {
        history.removeConversation(key)
        historyRevisions[key] = 0L
        return true
    }

    override fun trimExecutionBefore(key: String, beforeMs: Long): Boolean {
        ensureLoaded()
        val current = execution[key] ?: return false
        val records = current.records.filter { it.updatedAt >= beforeMs }
        val expired = current.expired.filter { it.expiredAt >= beforeMs }
        if (records.size == current.records.size && expired.size == current.expired.size) return false
        if (records.isEmpty() && expired.isEmpty()) {
            store.purgeKey(key)
            execution.remove(key)
            revisions.remove(key)
        } else {
            store.save(records.map(::row), expired, dirtyKeys = setOf(key))
            execution[key] = ExecutionState(records, expired)
            revisions[key] = (revisions[key] ?: 0L) + 1L
        }
        return true
    }

    override fun trimHistoryBefore(key: String, beforeMs: Long): Boolean {
        if (!history.shouldTrim(key, beforeMs)) return false
        history.removeConversation(key)
        historyRevisions[key] = 0L
        return true
    }

    override fun trimBefore(beforeMs: Long, protectedKeys: Set<String>, heldDigests: Set<String>) {
        ensureLoaded()
        val protectedDigests = protectedKeys.mapTo(HashSet()) { InputDigest.hex(it) }
        val effectiveHeld = heldDigests + protectedDigests
        val keys = execution.keys.toSet() + historyRevisions.keys
        for (key in keys) {
            if (key in protectedKeys || InputDigest.hex(key) in effectiveHeld) continue
            trimExecutionBefore(key, beforeMs)
            trimHistoryBefore(key, beforeMs)
        }
        history.trimBefore(beforeMs, effectiveHeld)
    }

    override fun clear(protectedKeys: Set<String>, heldDigests: Set<String>) {
        trimBefore(Long.MAX_VALUE, protectedKeys, heldDigests)
    }

    override fun census(): CodeModeKeptCensus = artifacts.census(location.dir, location.legacyFile)

    override fun close() {
        if (!store.release()) log("[code-mode] file repository closed with unsaved state pending")
    }

    private fun row(saved: CodeModeRecordSnapshot): CodeModeRecord =
        CodeModeRecordRestorer().value(saved).live()

    private fun ensureLoaded() {
        if (!loaded) load(Long.MAX_VALUE)
    }

    private data class ExecutionState(
        val records: List<CodeModeRecordSnapshot>,
        val expired: List<CodeModeExpiredSnapshot>,
    )
}

private const val FILE_HISTORY_MAX_BYTES = 256L * 1024 * 1024 // why: match the upstream 256 MiB history ceiling.

// why: the file adapter uses one owner generation because it holds no cross-process claim.
private const val FILE_OWNER_GENERATION = 1L
