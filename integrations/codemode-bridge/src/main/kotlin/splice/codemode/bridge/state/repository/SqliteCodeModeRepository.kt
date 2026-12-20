// NEW: W3-SQLite trial — scoped per-head SQLite WAL repository behind the immutable Code Mode repository
// interface. Production still selects the file repository until parity and benchmark evidence prove this one.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.core.util.LogSink
import java.nio.file.Path

internal class SqliteCodeModeRepository(
    override val location: CodeModeStateLocation,
    json: Json,
    log: LogSink = LogSink {},
    private val options: SqliteRepositoryOptions = SqliteRepositoryOptions(),
) : CodeModeSqliteTrialRepository {
    private val db = SqliteDatabase(location, log, options)
    private val execution = SqliteCodeModeExecutionTable(json)
    private val history = SqliteCodeModeHistoryTable(json)
    private val files = SqliteCodeModeFiles()
    private val maintenance = SqliteCodeModeMaintenance(db, json, execution, history, files)
    private val handover = SqliteCodeHandover(db, execution, history)

    override val ownerGeneration: Long get() = db.ownerGeneration

    override fun load(maxBytes: Long): CodeModeRepositorySnapshot {
        if (maxBytes < 1L) throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "load bound must be positive")
        return db.snapshot { conn ->
            val loaded = execution.load(conn)
            loaded.copy(historyRevisions = history.revisions(conn))
        }
    }

    override fun save(
        key: String,
        expectedRevision: Long,
        records: List<CodeModeRecordSnapshot>,
        expired: List<CodeModeExpiredSnapshot>,
    ): CodeModeRepositoryWrite = db.write { conn ->
        execution.save(conn, scope(key), expectedRevision, records, expired)
    }

    override fun readHistory(key: String): CodeModeHistoryState? = db.snapshot { conn -> history.read(conn, key) }

    override fun appendHistory(
        key: String,
        expectedRevision: Long,
        prepared: CodeModeHistoryPrepared,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite = db.write { conn ->
        history.append(conn, scope(key), expectedRevision, prepared, state)
    }

    override fun replaceHistory(
        key: String,
        deltas: List<CodeModeHistoryDelta>,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite = db.write { conn ->
        history.replace(conn, scope(key), deltas, state)
    }

    override fun removeHistory(key: String): Boolean = db.write { conn -> history.remove(conn, key, ownerGeneration) }

    override fun trimExecutionBefore(key: String, beforeMs: Long): Boolean = maintenance.trimExecution(key, beforeMs)

    override fun trimHistoryBefore(key: String, beforeMs: Long): Boolean = maintenance.trimHistory(key, beforeMs)

    override fun trimBefore(beforeMs: Long, protectedKeys: Set<String>, heldDigests: Set<String>) {
        maintenance.trimBefore(beforeMs, protectedKeys, heldDigests)
    }

    override fun clear(protectedKeys: Set<String>, heldDigests: Set<String>) {
        maintenance.clear(protectedKeys, heldDigests)
    }

    override fun census(): CodeModeKeptCensus = maintenance.census()

    override fun rows(): CodeModeRepositoryRows = maintenance.rows()

    override fun backup(target: Path) {
        maintenance.backup(target)
    }

    override fun exportDowngrade(target: Path) {
        maintenance.exportDowngrade(target)
    }

    override fun integrityCheck(): CodeModeRepositoryIntegrity = maintenance.integrityCheck()

    override fun retire(heldKeys: Set<String>): Set<String> = handover.retire(heldKeys)

    override fun adopt(key: String): Long? = handover.adopt(key)

    override fun releaseHold(key: String) {
        handover.releaseHold(key)
    }

    override fun close() {
        try {
            handover.releaseAllForClose()
        } finally {
            db.close()
        }
    }

    private fun scope(key: String): SqliteWriteScope = SqliteWriteScope(key, ownerGeneration, options.clock)

    fun pragmas(): Map<String, String> = db.pragmas()

    fun engineVersion(): String = db.engineVersion()

    fun pageCount(): Int = db.pageCount()

    fun setPageLimit(pages: Int) {
        db.setPageLimit(pages)
    }
}
