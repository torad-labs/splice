// NEW: W3-SQLite trial — row-aware census, trim, clear, online backup and downgrade copy for one head DB.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModePersistedState
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.codemode.bridge.state.kept.CodeModeStoreArtifacts
import splice.core.perf.InputDigest
import java.nio.file.Path

/** Repository-level maintenance operations over the SQLite execution and history tables. */
internal class SqliteCodeModeMaintenance(
    private val db: SqliteDatabase,
    private val json: Json,
    private val execution: SqliteCodeModeExecutionTable,
    private val history: SqliteCodeModeHistoryTable,
    private val files: SqliteCodeModeFiles,
) {
    private val artifacts = CodeModeStoreArtifacts()

    fun census(): CodeModeKeptCensus = artifacts.census(db.location.dir, db.location.legacyFile)

    fun rows(): CodeModeRepositoryRows = db.read { conn ->
        val exec = execution.counts(conn)
        val hist = history.counts(conn)
        CodeModeRepositoryRows(
            executionConversations = exec.conversations,
            executionRecords = exec.records,
            expiredMarkers = exec.markers,
            historyConversations = hist.conversations,
            historyPosts = hist.posts,
        )
    }

    fun backup(target: Path) {
        rejectDatabaseTarget(target)
        files.prepareBackupTarget(target)
        db.backupTo(target)
    }

    fun exportDowngrade(target: Path) {
        rejectDatabaseTarget(target)
        val snapshot = db.snapshot { conn -> execution.load(conn) }
        val state = CodeModePersistedState(records = snapshot.records, expired = snapshot.expired)
        val text = encodeDowngrade(state)
        files.writeDowngrade(target, text)
    }

    fun integrityCheck(): CodeModeRepositoryIntegrity = db.integrity()

    fun trimExecution(key: String, beforeMs: Long): Boolean =
        db.write { conn -> execution.trim(conn, key, beforeMs) }

    fun trimHistory(key: String, beforeMs: Long): Boolean =
        db.write { conn -> history.trim(conn, key, beforeMs) }

    fun trimBefore(
        beforeMs: Long,
        protectedKeys: Set<String>,
        heldDigests: Set<String>,
    ) {
        val effectiveHeld = heldDigests + db.holds.activeDigests()
        db.write { conn ->
            val keys = allKeys(conn)
            for (key in keys) {
                if (key in protectedKeys || InputDigest.hex(key) in effectiveHeld) continue
                execution.trim(conn, key, beforeMs)
                history.trim(conn, key, beforeMs)
            }
        }
    }

    fun clear(protectedKeys: Set<String>, heldDigests: Set<String>) {
        trimBefore(Long.MAX_VALUE, protectedKeys, heldDigests)
    }

    private fun encodeDowngrade(state: CodeModePersistedState): String = try {
        json.encodeToString(CodeModePersistedState.serializer(), state)
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "downgrade state cannot be encoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "downgrade state cannot be encoded", failure)
    }

    private fun rejectDatabaseTarget(target: Path) {
        val normalized = target.toAbsolutePath().normalize()
        val database = db.databasePath.toAbsolutePath().normalize()
        val forbidden = listOf(database) + SIDECAR_SUFFIXES.map { database.resolveSibling("${database.fileName}$it") }
        if (normalized in forbidden) {
            throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "backup target is the live database")
        }
    }

    private fun allKeys(conn: java.sql.Connection): List<String> =
        conn.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT key FROM conversations UNION SELECT key FROM history_conversations",
            ).use { rows ->
                val keys = mutableListOf<String>()
                while (rows.next()) keys += rows.getString(1)
                keys
            }
        }
}

private val SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")
