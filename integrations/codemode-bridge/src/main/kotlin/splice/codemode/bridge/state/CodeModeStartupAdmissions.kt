// NEW: only proven unexecuted source is retryable; every dispatch is durably no-rerun first.
package splice.codemode.bridge.state

import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeClientStart
import splice.codemode.bridge.CodeModeDispatchStage
import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeStore
import splice.upstream.codemode.CodeModeCell

/** Owns generation tickets and retry-proof transitions through the existing exact-key changed-cell journal. */
internal class CodeModeStartupAdmissions(
    private val access: CodeModeRegistryAccess,
    private val records: List<CodeModeRecord>,
    private val history: CodeModeExpiredHistory,
    private val store: CodexCodeModeStore,
    private val config: CodeModeBridgeConfig,
    private val cells: MutableMap<String, CodeModeCell>,
) {
    private val cleanup = CodeModeCellCleanup(config.log)
    val entries = mutableMapOf<String, Long>()
    var generation = 0L
        private set

    fun stop() {
        generation++
    }

    /** A first admission is already LOST. Only a proven failed boot can be admitted again. */
    fun resume(record: CodeModeRecord): Boolean? = access.withKey(record.key) {
        when {
            record !in records -> null
            record.phase != CodeModePhase.STARTING -> false
            record.error != null || !prepared(record) -> false
            else -> reserve(record)
        }
    }

    /** Sealing an admitted item preserves its original stop generation; only a queued item needs a new ticket. */
    fun claim(record: CodeModeRecord, client: CodeModeClientStart?): Boolean = access.withKey(record.key) {
        if (record !in records || record.error != null) return@withKey false
        if (!prepared(record)) return@withKey false
        val ticket = entries[record.id]
        if (ticket == null && record.phase != CodeModePhase.STARTING) return@withKey false
        if (ticket != null && ticket != generation) return@withKey false
        val admittedGeneration = generation
        record.update {
            copy(
                phase = CodeModePhase.LOST,
                dispatch = checkNotNull(dispatch).copy(stage = CodeModeDispatchStage.DISPATCHED),
                dispatchStarted = true,
                nativeBatch = nativeBatch?.copy(dispatched = true),
                replayAnchors = if (client == null) replayAnchors else replayAnchors?.copy(client = client),
            )
        }
        store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
        entries[record.id] = admittedGeneration
        true
    }

    private fun prepared(record: CodeModeRecord): Boolean =
        record.state.dispatch?.stage == CodeModeDispatchStage.PREPARED

    private fun reserve(record: CodeModeRecord): Boolean {
        val admittedGeneration = generation
        record.update { copy(phase = CodeModePhase.LOST) }
        val snapshotGeneration = record.live.saveGeneration + 1
        try {
            store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
        } catch (error: CodeModePersistenceException) {
            // No dispatch occurred. Preserve the earlier proof unless a newer transition owns it.
            if (record.live.saveGeneration <= snapshotGeneration) {
                record.update { copy(phase = CodeModePhase.STARTING) }
            }
            throw error
        }
        entries[record.id] = admittedGeneration
        return true
    }

    /** A worker attaches only to the generation that admitted its source. */
    fun attach(record: CodeModeRecord, cell: CodeModeCell): Boolean = access.withKey(record.key) {
        val admittedGeneration = entries.remove(record.id)
        val rejected = admittedGeneration != generation || record !in records || record.error != null
        if (rejected) {
            cleanup.rejected(cell)
            if (record in records) {
                CodeModeRecordErrors.replace(
                    record,
                    record.error ?: "code-mode runtime stopped during startup; source was not rerun",
                    config.clock.millis(),
                )
                store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
            }
            false
        } else {
            record.update {
                copy(phase = CodeModePhase.ACTIVE, dispatch = dispatch?.copy(stage = CodeModeDispatchStage.ACCEPTED))
            }
            try {
                store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
            } catch (failure: CodeModePersistenceException) {
                record.update { copy(phase = CodeModePhase.LOST) }
                cleanup.rejected(cell)
                throw failure
            }
            cells[record.id] = cell
            true
        }
    }

    /** The typed runtime failure proved source was never sent, including across a head stop. */
    fun failed(record: CodeModeRecord) = access.withKey(record.key) {
        entries.remove(record.id)
        val now = config.clock.millis()
        record.update {
            copy(
                phase = CodeModePhase.STARTING,
                error = null,
                dispatch = checkNotNull(dispatch).copy(stage = CodeModeDispatchStage.PREPARED),
                dispatchStarted = false,
                progress = progress.copy(updatedAt = now),
            )
        }
        store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
    }

    /** A pre-ready local rejection forgets the dispatch ticket; its record is lost by the caller's cleanup. */
    fun release(record: CodeModeRecord): Unit = access.withKey(record.key) {
        entries.remove(record.id)
    }
}
