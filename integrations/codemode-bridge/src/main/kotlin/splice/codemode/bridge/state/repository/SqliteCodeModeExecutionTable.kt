// NEW: W3-SQLite trial — row-per-record execution table with revision and ownership predicates.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecordSnapshot
import splice.core.perf.InputDigest
import java.sql.Connection

/** Stores immutable execution snapshots and expiry markers in separate tables from history. */
internal class SqliteCodeModeExecutionTable(json: Json) {
    private val rows = SqliteCodeModeExecutionRows(json)

    fun load(conn: Connection): CodeModeRepositorySnapshot {
        val conversations = rows.conversationRows(conn)
        val records = rows.recordRows(conn)
        val markers = rows.markerRows(conn)
        val loadedRecords = mutableListOf<CodeModeRecordSnapshot>()
        val loadedExpired = mutableListOf<CodeModeExpiredSnapshot>()
        for ((key, _) in conversations) {
            loadedRecords += records[key].orEmpty()
            loadedExpired += markers[key].orEmpty()
        }
        return CodeModeRepositorySnapshot(
            records = loadedRecords,
            expired = loadedExpired.sortedBy(CodeModeExpiredSnapshot::expiredAt),
            executionRevisions = conversations.associate { it.key to it.revision },
            historyRevisions = emptyMap(),
        )
    }

    fun save(
        conn: Connection,
        scope: SqliteWriteScope,
        expectedRevision: Long,
        records: List<CodeModeRecordSnapshot>,
        expired: List<CodeModeExpiredSnapshot>,
    ): CodeModeRepositoryWrite {
        validate(scope.key, records, expired)
        val row = rows.conversation(conn, scope.key)
        ownershipWrite(row, scope.key, expectedRevision, scope.ownerGeneration)?.let { return it }
        if (records.isEmpty() && expired.isEmpty()) return deleteConversation(conn, scope, row)
        val activity = maxOf(
            records.maxOfOrNull(CodeModeRecordSnapshot::updatedAt) ?: NO_ACTIVITY,
            expired.maxOfOrNull(CodeModeExpiredSnapshot::expiredAt) ?: NO_ACTIVITY,
        )
        val updatedAt = if (activity == NO_ACTIVITY) scope.clock() else activity
        val written = writeConversation(conn, scope, row, expectedRevision, updatedAt)
        if (written != null) return written
        rows.replaceRecords(conn, scope.key, records)
        rows.replaceMarkers(conn, scope.key, expired)
        return CodeModeRepositoryWrite.Committed(expectedRevision + 1L)
    }

    fun trim(conn: Connection, key: String, beforeMs: Long): Boolean {
        val removedRecords = rows.deleteBefore(conn, "execution_records", "updated_at", key, beforeMs)
        val removedMarkers = rows.deleteBefore(conn, "expired_markers", "expired_at", key, beforeMs)
        val remaining = rows.remainingActivity(conn, key)
        if (remaining == null) {
            conn.prepareStatement("DELETE FROM conversations WHERE key = ?").use { statement ->
                statement.setString(1, key)
                statement.executeUpdate()
            }
        } else if (removedRecords + removedMarkers > 0) {
            conn.prepareStatement("UPDATE conversations SET updated_at = ? WHERE key = ?").use { statement ->
                statement.setLong(1, remaining)
                statement.setString(2, key)
                statement.executeUpdate()
            }
        }
        return removedRecords + removedMarkers > 0
    }

    fun counts(conn: Connection): ExecutionCounts = ExecutionCounts(
        conversations = rows.countRows(conn, "conversations"),
        records = rows.countRows(conn, "execution_records"),
        markers = rows.countRows(conn, "expired_markers"),
    )

    fun releaseOwnership(conn: Connection, ownerGeneration: Long, keepKeys: Set<String>): Int {
        if (keepKeys.isEmpty()) {
            return rows.updateWithArgs(
                conn,
                "UPDATE conversations SET owner_generation = 0 WHERE owner_generation = ?",
                listOf(ownerGeneration),
            )
        }
        val placeholders = keepKeys.joinToString(",") { "?" }
        return rows.updateWithArgs(
            conn,
            "UPDATE conversations SET owner_generation = 0 WHERE owner_generation = ? AND key NOT IN ($placeholders)",
            listOf(ownerGeneration) + keepKeys,
        )
    }

    fun claim(conn: Connection, key: String, ownerGeneration: Long): Long {
        conn.prepareStatement("UPDATE conversations SET owner_generation = ? WHERE key = ?").use { statement ->
            statement.setLong(1, ownerGeneration)
            statement.setString(2, key)
            statement.executeUpdate()
        }
        return rows.conversation(conn, key)?.revision ?: 0L
    }

    fun releaseKey(conn: Connection, key: String, ownerGeneration: Long): Boolean =
        rows.updateWithArgs(
            conn,
            "UPDATE conversations SET owner_generation = 0 WHERE key = ? AND owner_generation = ?",
            listOf(key, ownerGeneration),
        ) > 0

    private fun validate(key: String, records: List<CodeModeRecordSnapshot>, expired: List<CodeModeExpiredSnapshot>) {
        if (records.any { it.key != key } || expired.any { it.key != key }) {
            throw CodeModeSqliteException(
                SqliteFailureKind.INVALID,
                0,
                "execution rows do not belong to conversation ${key.take(SQLITE_KEY_LOG_CHARS)}",
            )
        }
    }

    private fun ownershipWrite(
        row: ExecutionConversationRow?,
        key: String,
        expectedRevision: Long,
        ownerGeneration: Long,
    ): CodeModeRepositoryWrite? = when {
        row == null && expectedRevision != 0L -> CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, 0L)
        row != null && row.owner != ownerGeneration -> CodeModeRepositoryWrite.NotOwner(key, ownerGeneration)
        row != null && row.revision != expectedRevision ->
            CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, row.revision)
        else -> null
    }

    private fun deleteConversation(
        conn: Connection,
        scope: SqliteWriteScope,
        row: ExecutionConversationRow?,
    ): CodeModeRepositoryWrite {
        if (row == null) return CodeModeRepositoryWrite.Committed(0L)
        val deleted = rows.updateWithArgs(
            conn,
            "DELETE FROM conversations WHERE key = ? AND revision = ? AND owner_generation = ?",
            listOf(scope.key, row.revision, scope.ownerGeneration),
        )
        if (deleted != 1) return recheck(conn, scope.key, row.revision, scope.ownerGeneration)
        rows.deleteKeyRows(conn, "execution_records", scope.key)
        rows.deleteKeyRows(conn, "expired_markers", scope.key)
        return CodeModeRepositoryWrite.Committed(row.revision + 1L)
    }

    private fun writeConversation(
        conn: Connection,
        scope: SqliteWriteScope,
        row: ExecutionConversationRow?,
        expectedRevision: Long,
        updatedAt: Long,
    ): CodeModeRepositoryWrite? {
        val newRevision = expectedRevision + 1L
        if (row == null) {
            val inserted = rows.updateWithArgs(
                conn,
                "INSERT INTO conversations(key, digest, revision, owner_generation, updated_at) VALUES(?,?,?,?,?)",
                listOf(scope.key, InputDigest.hex(scope.key), newRevision, scope.ownerGeneration, updatedAt),
            )
            return if (inserted == 1) {
                null
            } else {
                recheck(conn, scope.key, expectedRevision, scope.ownerGeneration)
            }
        }
        val sql = "UPDATE conversations SET revision = ?, updated_at = ? " +
            "WHERE key = ? AND revision = ? AND owner_generation = ?"
        val updated = rows.updateWithArgs(
            conn,
            sql,
            listOf(newRevision, updatedAt, scope.key, expectedRevision, scope.ownerGeneration),
        )
        return if (updated == 1) {
            null
        } else {
            recheck(conn, scope.key, expectedRevision, scope.ownerGeneration)
        }
    }

    private fun recheck(
        conn: Connection,
        key: String,
        expectedRevision: Long,
        ownerGeneration: Long,
    ): CodeModeRepositoryWrite {
        val current = rows.conversation(conn, key)
            ?: return CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, 0L)
        return if (current.owner != ownerGeneration) {
            CodeModeRepositoryWrite.NotOwner(key, ownerGeneration)
        } else {
            CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, current.revision)
        }
    }
}

// why: eight hex characters identify a conversation in logs without printing the key.
private const val SQLITE_KEY_LOG_CHARS = 8
private const val NO_ACTIVITY = Long.MIN_VALUE // why: sentinel below every timestamp so an empty save uses the clock.
