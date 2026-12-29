// NEW: the script driver's changes to a live code-mode record are made under the record's conversation key.
package splice.codemode.bridge.state

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeOmission
import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeStore
import splice.codemode.bridge.state.collection.CodeModeRecordKeys
import splice.codemode.bridge.state.diagnostics.CodeModeNativeBranch
import splice.core.memory.HeapCapacityException
import splice.core.util.HandledFailures
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import kotlin.concurrent.withLock

/** A change to a live record, run under its conversation's key. */
internal fun interface CodeModeRecordChange {
    operator fun invoke(record: CodeModeRecord)
}

/**
 * Every change the script's driver makes to a live record, made under the record's conversation key. The
 * source reader stages prefixes under that key (CodeModeSourceRecords), and a client-visible boundary
 * snapshots the whole batch while holding it. The driver once added tool calls outside that key, so a
 * snapshot's iteration met the add and ConcurrentModificationException killed the source reader. Source,
 * result and driver mutations now share the key; only the visible boundary performs the durable save.
 */
internal class CodeModeRecordChanges(
    private val access: CodeModeRegistryAccess,
    private val records: List<CodeModeRecord>,
    private val history: CodeModeExpiredHistory,
    private val store: CodexCodeModeStore,
    private val cells: MutableMap<String, CodeModeCell>,
    private val startup: CodeModeStartupAdmissions,
    private val config: CodeModeBridgeConfig,
) {
    private val cleanup = CodeModeCellCleanup(config.log)

    fun complete(record: CodeModeRecord, output: String, nativeOutput: JsonElement? = null) = access.withKey(
        record.key,
    ) {
        val stored = CodeModeWeight.STORED
        val replaced = record.progress.output
        CodeModeHeap.grow(record, (stored.text(output) - stored.text(replaced.orEmpty())).coerceAtLeast(0L)) { kept ->
            if (replaced != null && kept.output === replaced) stored.text(replaced) else 0L
        }
        startup.entries.remove(record.id)
        nativeOutput?.let { content ->
            CodeModeHeap.grow(record, stored.json(content)) { kept ->
                kept.nativeOutput?.let(stored::json) ?: 0L
            }
        }
        val now = config.clock.millis()
        record.update {
            copy(
                phase = CodeModePhase.COMPLETED,
                dispatch = dispatch?.finished(nativeBatch),
                progress = progress.copy(
                    nativeOutput = nativeOutput,
                    output = output,
                    completionError = null,
                    updatedAt = now,
                ),
            )
        }
        record.live.cellStartedAt = null
        cleanup.dispose(cells.remove(record.id))
        store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
    }

    fun lose(record: CodeModeRecord, message: String, cancellation: CancellationException?) =
        access.withKey(record.key) {
            startup.entries.remove(record.id)
            record.live.cellStartedAt = null
            CodeModeRecordErrors.replace(record, message, config.clock.millis())
            cleanup.dispose(cells.remove(record.id))
            try {
                store.save(records, history.entries, dirtyKeys = setOf(record.key), changedRecord = record)
            } catch (error: CodeModePersistenceException) {
                if (cancellation == null) throw error
                cancellation.addSuppressed(error)
            }
        }

    /** Only witnessed edits retire completed input. Missing history and partial ancestry remain retryable views. */
    fun retireNative(omissions: List<CodeModeOmission>) {
        omissions.filter(::permanentNative).groupBy { it.record.key }.forEach { (key, rejected) ->
            access.withKey(key) {
                val ids = rejected.map { it.record.id }.toSet()
                val retired = records.filter { it.key == key && it.phase == CodeModePhase.COMPLETED }
                    .filter(::sourceSettled).filterNot(CodeModeNativeChain::retired).filter { record ->
                        generateSequence(record) { it.nativeParent }.takeWhile { it.key == key }.any { it.id in ids }
                    }
                if (retired.isEmpty()) return@withKey
                val stored = CodeModeWeight.STORED
                retired.forEach { record ->
                    CodeModeHeap.grow(
                        record,
                        (stored.text(CODE_MODE_NATIVE_RETIRED) - stored.text(record.error.orEmpty())).coerceAtLeast(0L),
                    )
                }
                retired.forEach { record ->
                    startup.entries.remove(record.id)
                    record.update {
                        copy(
                            error = CODE_MODE_NATIVE_RETIRED,
                            carry = carry.copy(segments = emptyList()),
                            nativeBaseId = null,
                            replayAnchors = replayAnchors?.copy(native = emptyMap(), nativeFollowing = emptyMap()),
                        )
                    }
                    record.live.nativeParent = null
                }
                // Remaining active descendants retain an unknown-parent witness, never the retired payload.
                records.filter { it.key == key && it.nativeParent?.let(CodeModeNativeChain::retired) == true }
                    .forEach { it.live.nativeParent = null }
                store.save(records, history.entries, dirtyKeys = setOf(key))
            }
        }
    }

    private fun sourceSettled(record: CodeModeRecord): Boolean {
        val state = record.sourceState ?: return true
        return state.complete && (state.usage == null || state.consumed)
    }

    private fun permanentNative(omission: CodeModeOmission): Boolean {
        val rejected = omission.nativeRejection ?: return false
        return when (rejected.branch) {
            CodeModeNativeBranch.PAYLOAD, CodeModeNativeBranch.NATIVE_ORDER -> true
            CodeModeNativeBranch.UNEXPECTED ->
                rejected.following == true && rejected.evidence?.witness?.resolved == true
            CodeModeNativeBranch.ABSENT, CodeModeNativeBranch.COUNT -> false
        }
    }

    /** A stop is not a use. Every live cell closes without changing its record's last-use timestamp. */
    fun onHeadStop() {
        val keys = access.monitor.withLock {
            startup.stop()
            records.map(CodeModeRecord::key).distinct()
        }
        keys.forEach { stopConversation(it) }
    }

    /** #525: the conversations whose records this head holds in memory now. */
    fun conversations(): Set<String> = access.monitor.withLock { records.mapTo(HashSet(), CodeModeRecord::key) }

    /** What a stop gives one conversation: its live cells close and its unfinished records are lost, then it is
     *  saved. #525 (2026-11-12): a retiring head gives it to each conversation as it lets that one go, and closes
     *  with [close] what else of each record runs (a native cell handed to the pool), which a whole stop closes at
     *  once afterwards. */
    fun stopConversation(key: String, close: CodeModeRecordChange = CodeModeRecordChange {}) {
        access.withKey(key) {
            CodeModeRecordKeys.of(records, key).filter { it.phase != CodeModePhase.COMPLETED && !it.terminal() }
                .filter { it.phase != CodeModePhase.STARTING }.forEach { record ->
                    cleanup.dispose(cells.remove(record.id))
                    cleanup.dispose { close(record) }
                    record.live.cellStartedAt = null
                    CodeModeRecordErrors.replace(
                        record,
                        "completed client call ids=${record.results.keys}; source was not rerun",
                    )
                }
            store.save(records, history.entries, dirtyKeys = setOf(key))
        }
    }

    /** A retry's ownership read shares the driver's key, without sweeping or ending any source. */
    fun clientIds(record: CodeModeRecord): Set<String> = access.withKey(record.key) { record.clientIds() }

    /** Acceptance reserves the result, media and wire proof before the same keyed mutation. */
    fun acceptResults(
        record: CodeModeRecord,
        digest: String,
        supplied: Map<String, CodeModeResult>,
        media: Map<String, List<JsonElement>>,
        clientOutputDigests: Map<String, String>,
    ) = access.withKey(record.key) {
        // The prior issuance is already durable. New results and the worker's next step commit together.
        if (records.none { it === record }) return@withKey
        val fresh = record.accepted.changes(supplied)
        CodeModeHeap.grow(record, record.accepted.heapGrowth(fresh, media, clientOutputDigests)) { kept ->
            record.accepted.kept(kept, fresh)
        }
        val now = config.clock.millis()
        record.update {
            copy(
                progress = progress.copy(lastDigest = digest, updatedAt = now),
                accepted = accepted.accepting(fresh, media, clientOutputDigests),
                dispatch = if (fresh.isEmpty()) dispatch else dispatch?.delivered(),
            )
        }
    }

    /** A change the record's next save carries. */
    fun edit(
        record: CodeModeRecord,
        growthBytes: Long = 0L,
        change: CodeModeRecordChange,
    ) = access.withKey(record.key) {
        CodeModeHeap.grow(record, growthBytes)
        change(record)
    }

    /** A change saved with its conversation under the same hold; [undo] runs when the save fails. */
    fun save(
        record: CodeModeRecord,
        undo: CodeModeRecordChange = CodeModeRecordChange {},
        growthBytes: Long = 0L,
        wholeKey: Boolean = false,
        change: CodeModeRecordChange,
    ) = access.withKey(record.key) {
        CodeModeHeap.grow(record, growthBytes)
        change(record)
        try {
            store.save(
                records,
                history.entries,
                dirtyKeys = setOf(record.key),
                changedRecord = record.takeUnless { wholeKey },
            )
        } catch (error: CodeModePersistenceException) {
            undo(record)
            throw error
        }
    }
}

/** Loss must finish even at capacity. The empty error is already covered by the record's charge. */
internal object CodeModeRecordErrors {
    fun replace(record: CodeModeRecord, message: String, now: Long? = null) {
        val stored = CodeModeWeight.STORED
        val replaced = record.error
        val growth = (stored.text(message) - stored.text(replaced.orEmpty())).coerceAtLeast(0L)
        val detail = try {
            CodeModeHeap.grow(record, growth) { kept ->
                if (replaced === message) {
                    0L
                } else if (replaced != null && kept.error === replaced) {
                    stored.text(replaced)
                } else {
                    0L
                }
            }
            message
        } catch (failure: HeapCapacityException) {
            HandledFailures.record("codex.record_changes.loss_error_capacity", failure)
            ""
        }
        record.update {
            copy(
                phase = CodeModePhase.LOST,
                error = detail,
                dispatch = dispatch?.interrupted(),
                progress = if (now == null) progress else progress.copy(updatedAt = now),
            )
        }
    }
}
