// NEW: W3-SQLite trial — shared JDBC statement, query and rollback helpers for one head's database.
package splice.codemode.bridge.state.repository

import splice.core.util.HandledFailures
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException

internal class SqliteCodeModeSql {
    fun execute(conn: Connection, statementSql: String) {
        conn.createStatement().use { statement -> statement.execute(statementSql) }
    }

    fun executeUpdate(conn: Connection, statementSql: String): Int =
        conn.createStatement().use { statement -> statement.executeUpdate(statementSql) }

    fun rollback(conn: Connection) {
        try {
            execute(conn, SQL_ROLLBACK)
        } catch (failure: SQLException) {
            HandledFailures.record("codemode.sqlite.rollback_failure", failure)
        }
    }

    fun abort(conn: Connection, original: Throwable) {
        try {
            execute(conn, SQL_ROLLBACK)
        } catch (failure: SQLException) {
            original.addSuppressed(failure)
        }
    }

    fun queryString(conn: Connection, query: String): String? =
        conn.createStatement().use { statement ->
            statement.executeQuery(query).use { rows ->
                if (rows.next()) rows.getString(1) else null
            }
        }

    fun queryStrings(conn: Connection, query: String): List<String> =
        conn.createStatement().use { statement ->
            statement.executeQuery(query).use { rows -> collectStrings(rows) }
        }

    fun escape(value: String): String = value.replace("'", "''")

    fun pauseBeforeBusyRetry(delayMs: Long) {
        try {
            Thread.sleep(delayMs)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CodeModeSqliteException(
                SqliteFailureKind.IO,
                0,
                "interrupted while waiting for a busy SQLite database",
                failure,
            )
        }
    }

    private fun collectStrings(rows: ResultSet): List<String> {
        val values = mutableListOf<String>()
        while (rows.next()) values += rows.getString(1)
        return values
    }
}

private const val SQL_ROLLBACK = "ROLLBACK"
