package splice.codemode.bridge.state.repository

import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.state.kept.CodeModeKeptCensus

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

/** Exact execution snapshots and upstream history have independent revisions and retention. */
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
