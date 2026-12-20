// NEW: W3-SQLite trial — one immutable durable repository contract shared by the file adapter and the
// scoped per-head SQLite WAL prototype. Production still opens the existing file store by default.
package splice.codemode.bridge.state.repository

import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import java.nio.file.Path

/** One consistent read of a head's durable execution state and the revision of every conversation. */
internal data class CodeModeRepositorySnapshot(
    val records: List<CodeModeRecordSnapshot>,
    val expired: List<CodeModeExpiredSnapshot>,
    val executionRevisions: Map<String, Long>,
    val historyRevisions: Map<String, Long>,
)

/** Result of a guarded write: committed revision, stale revision, or a conversation another owner holds. */
internal sealed class CodeModeRepositoryWrite {
    data class Committed(val revision: Long) : CodeModeRepositoryWrite()

    data class RevisionConflict(val key: String, val expected: Long, val actual: Long) : CodeModeRepositoryWrite()

    data class NotOwner(val key: String, val ownerGeneration: Long) : CodeModeRepositoryWrite()
}

/** Result of a repository-level integrity check. */
internal data class CodeModeRepositoryIntegrity(val ok: Boolean, val detail: String)

/** Row census for the SQLite trial (the file adapter reports only file census through kept maintenance). */
internal data class CodeModeRepositoryRows(
    val executionConversations: Long,
    val executionRecords: Long,
    val expiredMarkers: Long,
    val historyConversations: Long,
    val historyPosts: Long,
)

/** Which repository implementation the trial opener selects. Production never calls this selector yet. */
internal enum class CodeModeRepositoryKind { FILE, SQLITE }

/**
 * The durable repository behind Code Mode's immutable snapshots. Implementations own exact upstream
 * history, execution records, expiry markers, row/file-aware maintenance, and ownership fencing.
 */
internal interface CodeModeDurableRepository : AutoCloseable {
    val location: CodeModeStateLocation

    /** This writer's store ownership generation; a write requires the conversation to name this generation. */
    val ownerGeneration: Long

    fun load(maxBytes: Long = Long.MAX_VALUE): CodeModeRepositorySnapshot

    fun save(
        key: String,
        expectedRevision: Long,
        records: List<CodeModeRecordSnapshot>,
        expired: List<CodeModeExpiredSnapshot>,
    ): CodeModeRepositoryWrite

    fun readHistory(key: String): CodeModeHistoryState?

    fun appendHistory(
        key: String,
        expectedRevision: Long,
        prepared: CodeModeHistoryPrepared,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite

    fun replaceHistory(
        key: String,
        deltas: List<CodeModeHistoryDelta>,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite

    fun removeHistory(key: String): Boolean

    fun trimExecutionBefore(key: String, beforeMs: Long): Boolean

    fun trimHistoryBefore(key: String, beforeMs: Long): Boolean

    fun trimBefore(
        beforeMs: Long,
        protectedKeys: Set<String> = emptySet(),
        heldDigests: Set<String> = emptySet(),
    )

    fun clear(
        protectedKeys: Set<String> = emptySet(),
        heldDigests: Set<String> = emptySet(),
    )

    fun census(): CodeModeKeptCensus
}

/** Additional SQLite trial operations: online backup, downgrade export, integrity and handover fencing. */
internal interface CodeModeSqliteTrialRepository : CodeModeDurableRepository {
    fun rows(): CodeModeRepositoryRows

    /** Writes a consistent online backup (SQLite backup API) to [target], owner-only. */
    fun backup(target: Path)

    /** Writes a downgrade copy of the execution state in the legacy single-file JSON shape, owner-only. */
    fun exportDowngrade(target: Path)

    fun integrityCheck(): CodeModeRepositoryIntegrity

    /** Takes per-conversation `.held` locks for [heldKeys] and releases ownership of every other conversation. */
    fun retire(heldKeys: Set<String>): Set<String>

    /** Claims a released or held-elsewhere-free conversation into this owner; null while `.held` is locked. */
    fun adopt(key: String): Long?

    /** Releases one conversation's hold and ownership, as when its last turn ends after a retire. */
    fun releaseHold(key: String)
}
