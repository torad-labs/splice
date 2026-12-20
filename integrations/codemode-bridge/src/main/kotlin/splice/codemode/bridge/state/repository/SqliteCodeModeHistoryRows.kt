// NEW: W3-SQLite trial — row queries and delta JSON encoding for the history tables.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import java.sql.Connection

internal data class HistoryConversationRow(
    val revision: Long,
    val nextId: Long,
    val owner: Long,
    val updatedAt: Long,
)

/** Row-level SQL and JSON helpers for [SqliteCodeModeHistoryTable]. */
internal class SqliteCodeModeHistoryRows(private val json: Json) {
    fun insertPost(conn: Connection, key: String, delta: CodeModeHistoryDelta, now: Long) {
        val text = encodeDelta(delta)
        conn.prepareStatement(
            "INSERT INTO history_posts(key, revision, post_id, delta, updated_at) VALUES(?,?,?,?,?)",
        ).use { statement ->
            statement.setString(1, key)
            statement.setLong(2, delta.revision)
            statement.setLong(SQL_ARG_3, delta.post.id)
            statement.setString(SQL_ARG_4, text)
            statement.setLong(SQL_ARG_5, now)
            statement.executeUpdate()
        }
    }

    fun postDeltas(conn: Connection, key: String): List<String> =
        conn.prepareStatement("SELECT delta FROM history_posts WHERE key = ? ORDER BY revision ASC").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                val values = mutableListOf<String>()
                while (rows.next()) values += rows.getString(1)
                values
            }
        }

    fun historyConversation(conn: Connection, key: String): HistoryConversationRow? =
        conn.prepareStatement(
            "SELECT revision, next_id, owner_generation, updated_at FROM history_conversations WHERE key = ?",
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                if (!rows.next()) {
                    null
                } else {
                    HistoryConversationRow(
                        rows.getLong(1),
                        rows.getLong(2),
                        rows.getLong(SQL_ARG_3),
                        rows.getLong(SQL_ARG_4),
                    )
                }
            }
        }

    fun deletePosts(conn: Connection, key: String) {
        conn.prepareStatement("DELETE FROM history_posts WHERE key = ?").use { statement ->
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

    fun decodeDelta(text: String): CodeModeHistoryDelta = try {
        json.decodeFromString(CodeModeHistoryDelta.serializer(), text)
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "history delta cannot be decoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.CORRUPT, 0, "history delta cannot be decoded", failure)
    }

    private fun encodeDelta(delta: CodeModeHistoryDelta): String = try {
        json.encodeToString(CodeModeHistoryDelta.serializer(), delta)
    } catch (failure: SerializationException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "history delta cannot be encoded", failure)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "history delta cannot be encoded", failure)
    }
}
