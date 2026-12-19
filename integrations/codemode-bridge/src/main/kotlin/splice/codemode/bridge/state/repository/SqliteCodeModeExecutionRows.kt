// NEW: W3-SQLite trial — row queries, upserts and JSON encoding for the execution tables.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeExpiredSnapshot
import splice.codemode.bridge.CodeModeRecordSnapshot
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException

internal data class ExecutionCounts(
    val conversations: Long,
    val records: Long,
    val markers: Long,
)

internal data class ExecutionConversationRow(val key: String, val revision: Long, val owner: Long)

/** Row-level SQL and encoding helpers for [SqliteCodeModeExecutionTable]. */
internal class SqliteCodeModeExecutionRows(private val json: Json) {
    private val stringList = ListSerializer(String.serializer())

    fun replaceRecords(conn: Connection, key: String, records: List<CodeModeRecordSnapshot>) {
        val existing = existingRecordIds(conn, key)
        val incoming = records.mapTo(HashSet(), CodeModeRecordSnapshot::id)
        for (id in existing - incoming) {
            conn.prepareStatement("DELETE FROM execution_records WHERE key = ? AND record_id = ?").use { statement ->
                statement.setString(1, key)
                statement.setString(2, id)
                statement.executeUpdate()
            }
        }
        val text = "INSERT INTO execution_records(key, record_id, ordinal, updated_at, snapshot) VALUES(?,?,?,?,?) " +
            "ON CONFLICT(key, record_id) DO UPDATE SET ordinal = excluded.ordinal, " +
            "updated_at = excluded.updated_at, snapshot = excluded.snapshot"
        conn.prepareStatement(text).use { statement ->
            records.forEachIndexed { index, record ->
                statement.setString(1, key)
                statement.setString(2, record.id)
                statement.setInt(SQL_ARG_3, index)
                statement.setLong(SQL_ARG_4, record.updatedAt)
                statement.setString(SQL_ARG_5, encodeRecord(record))
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    fun replaceMarkers(conn: Connection, key: String, expired: List<CodeModeExpiredSnapshot>) {
        deleteKeyRows(conn, "expired_markers", key)
        val text = "INSERT INTO expired_markers(key, ordinal, last_digest, result_ids, expired_at) VALUES(?,?,?,?,?)"
        conn.prepareStatement(text).use { statement ->
            expired.forEachIndexed { index, marker ->
                statement.setString(1, key)
                statement.setInt(2, index)
                statement.setString(SQL_ARG_3, marker.lastDigest)
                statement.setString(SQL_ARG_4, encodeResults(marker.resultIds))
                statement.setLong(SQL_ARG_5, marker.expiredAt)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    fun conversationRows(conn: Connection): List<ExecutionConversationRow> =
        conn.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT key, revision, owner_generation FROM conversations ORDER BY updated_at ASC, key ASC",
            ).use { rows ->
                val entries = mutableListOf<ExecutionConversationRow>()
                while (rows.next()) {
                    entries += ExecutionConversationRow(rows.getString(1), rows.getLong(2), rows.getLong(SQL_ARG_3))
                }
                entries
            }
        }

    fun conversation(conn: Connection, key: String): ExecutionConversationRow? =
        conn.prepareStatement(
            "SELECT key, revision, owner_generation FROM conversations WHERE key = ?",
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                if (!rows.next()) {
                    null
                } else {
                    ExecutionConversationRow(rows.getString(1), rows.getLong(2), rows.getLong(SQL_ARG_3))
                }
            }
        }

    fun recordRows(conn: Connection): Map<String, List<CodeModeRecordSnapshot>> {
        val grouped = mutableMapOf<String, MutableList<CodeModeRecordSnapshot>>()
        conn.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT key, snapshot FROM execution_records ORDER BY key ASC, ordinal ASC",
            ).use { rows ->
                while (rows.next()) {
                    val key = rows.getString(1)
                    grouped.getOrPut(key) { mutableListOf() }.add(decodeRecord(rows.getString(2)))
                }
            }
        }
        return grouped
    }

    fun markerRows(conn: Connection): Map<String, List<CodeModeExpiredSnapshot>> {
        val grouped = mutableMapOf<String, MutableList<CodeModeExpiredSnapshot>>()
        conn.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT key, last_digest, result_ids, expired_at FROM expired_markers ORDER BY key ASC, ordinal ASC",
            ).use { rows ->
                while (rows.next()) {
                    val key = rows.getString(1)
                    grouped.getOrPut(key) { mutableListOf() }.add(
                        CodeModeExpiredSnapshot(
                            key,
                            rows.getString(2),
                            decodeResults(rows.getString(SQL_ARG_3)),
                            rows.getLong(SQL_ARG_4),
                        ),
                    )
                }
            }
        }
        return grouped
    }

    fun deleteBefore(conn: Connection, table: String, column: String, key: String, beforeMs: Long): Int =
        updateWithArgs(
            conn,
            "DELETE FROM $table WHERE key = ? AND $column < ?",
            listOf(key, beforeMs),
        )

    fun remainingActivity(conn: Connection, key: String): Long? {
        val records = maxActivity(conn, "execution_records", "updated_at", key)
        val markers = maxActivity(conn, "expired_markers", "expired_at", key)
        return when {
            records == null -> markers
            markers == null -> records
            else -> maxOf(records, markers)
        }
    }

    fun deleteKeyRows(conn: Connection, table: String, key: String) {
        conn.prepareStatement("DELETE FROM $table WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeUpdate()
        }
    }

    fun countRows(conn: Connection, table: String): Long =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $table").use { rows ->
                if (rows.next()) rows.getLong(1) else 0L
            }
        }

    fun updateWithArgs(conn: Connection, sql: String, args: List<Any>): Int =
        conn.prepareStatement(sql).use { statement ->
            bind(statement, args)
            statement.executeUpdate()
        }

    private fun existingRecordIds(conn: Connection, key: String): Set<String> =
        conn.prepareStatement("SELECT record_id FROM execution_records WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                val ids = mutableSetOf<String>()
                while (rows.next()) ids += rows.getString(1)
                ids
            }
        }

    private fun maxActivity(conn: Connection, table: String, column: String, key: String): Long? =
        conn.prepareStatement("SELECT MAX($column) FROM $table WHERE key = ?").use { statement ->
            statement.setString(1, key)
            readMax(statement.executeQuery())
        }

    private fun readMax(rows: ResultSet): Long? = rows.use {
        if (!it.next()) return@use null
        val value = it.getLong(1)
        if (it.wasNull()) null else value
    }

    private fun encodeRecord(record: CodeModeRecordSnapshot): String = try {
        json.encodeToString(CodeModeRecordSnapshot.serializer(), record)
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "execution snapshot cannot be encoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "execution snapshot cannot be encoded", failure)
    }

    private fun decodeRecord(text: String): CodeModeRecordSnapshot = try {
        json.decodeFromString(CodeModeRecordSnapshot.serializer(), text)
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "execution snapshot cannot be decoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "execution snapshot cannot be decoded", failure)
    }

    private fun encodeResults(ids: Set<String>): String = json.encodeToString(stringList, ids.toList())

    private fun decodeResults(text: String): Set<String> = try {
        json.decodeFromString(stringList, text).toSet()
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "expired result ids cannot be decoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "expired result ids cannot be decoded", failure)
    }

    private fun bind(statement: PreparedStatement, args: List<Any>) {
        args.forEachIndexed { index, value ->
            when (value) {
                is String -> statement.setString(index + 1, value)
                is Long -> statement.setLong(index + 1, value)
                is Int -> statement.setInt(index + 1, value)
                else -> throw SQLException("unsupported SQL bind type")
            }
        }
    }
}
