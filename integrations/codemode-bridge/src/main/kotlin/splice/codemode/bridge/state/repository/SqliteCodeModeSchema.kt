// NEW: W3-SQLite trial — explicit schema ownership, version refusal and store ownership generation allocation.
package splice.codemode.bridge.state.repository

import java.sql.Connection

internal class SqliteCodeModeSchema(private val sql: SqliteCodeModeSql) {
    fun initialize(conn: Connection) {
        conn.createStatement().use { statement ->
            for (ddl in SQL_SCHEMA) statement.executeUpdate(ddl)
        }
        val version = sql.queryString(conn, "SELECT value FROM meta WHERE name = 'schema_version'")
        when (version) {
            null -> sql.executeUpdate(
                conn,
                "INSERT INTO meta(name, value) VALUES('schema_version', '$SQLITE_SCHEMA_VERSION')",
            )
            SQLITE_SCHEMA_VERSION.toString() -> Unit
            else -> throw CodeModeSqliteException(
                SqliteFailureKind.INVALID,
                0,
                "unsupported code-mode SQLite schema version $version",
            )
        }
    }

    fun allocateGeneration(conn: Connection, held: Set<String>): Long {
        val existing = sql.queryString(conn, "SELECT value FROM meta WHERE name = 'owner_generation'")
        if (existing == null) {
            sql.executeUpdate(conn, "INSERT INTO meta(name, value) VALUES('owner_generation', '1')")
        } else {
            sql.executeUpdate(
                conn,
                "UPDATE meta SET value = CAST(value AS INTEGER) + 1 WHERE name = 'owner_generation'",
            )
        }
        val generation = sql.queryString(conn, "SELECT value FROM meta WHERE name = 'owner_generation'")
            ?.toLongOrNull()
            ?: throw CodeModeSqliteException(SqliteFailureKind.INVALID, 0, "owner generation was not allocated")
        claimTables(conn, generation, held)
        return generation
    }

    private fun claimTables(conn: Connection, generation: Long, held: Set<String>) {
        for (table in OWNERSHIP_TABLES) {
            if (held.isEmpty()) {
                sql.executeUpdate(conn, "UPDATE $table SET owner_generation = $generation")
            } else {
                claimUnheld(conn, table, generation, held)
            }
        }
    }

    private fun claimUnheld(conn: Connection, table: String, generation: Long, held: Set<String>) {
        for ((key, digest) in queryKeyDigests(conn, table)) {
            if (digest !in held) updateOwnership(conn, table, key, generation)
        }
    }

    private fun queryKeyDigests(conn: Connection, table: String): List<Pair<String, String>> =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT key, digest FROM $table").use { rows ->
                val entries = mutableListOf<Pair<String, String>>()
                while (rows.next()) entries += rows.getString(1) to rows.getString(2)
                entries
            }
        }

    private fun updateOwnership(conn: Connection, table: String, key: String, generation: Long) {
        conn.prepareStatement("UPDATE $table SET owner_generation = ? WHERE key = ?").use { statement ->
            statement.setLong(1, generation)
            statement.setString(2, key)
            statement.executeUpdate()
        }
    }
}

// why: first schema revision; any other version refuses open instead of migrating.
private const val SQLITE_SCHEMA_VERSION = 1
private val OWNERSHIP_TABLES = listOf("conversations", "history_conversations")

private val SQL_SCHEMA = listOf(
    """
    CREATE TABLE IF NOT EXISTS meta(
        name TEXT PRIMARY KEY,
        value TEXT NOT NULL
    )
    """.trimIndent(),
    """
    CREATE TABLE IF NOT EXISTS conversations(
        key TEXT PRIMARY KEY,
        digest TEXT NOT NULL,
        revision INTEGER NOT NULL,
        owner_generation INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    )
    """.trimIndent(),
    """
    CREATE TABLE IF NOT EXISTS execution_records(
        key TEXT NOT NULL,
        record_id TEXT NOT NULL,
        ordinal INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        snapshot TEXT NOT NULL,
        PRIMARY KEY(key, record_id)
    )
    """.trimIndent(),
    "CREATE INDEX IF NOT EXISTS idx_exec_key_updated ON execution_records(key, updated_at)",
    """
    CREATE TABLE IF NOT EXISTS expired_markers(
        key TEXT NOT NULL,
        ordinal INTEGER NOT NULL,
        last_digest TEXT NOT NULL,
        result_ids TEXT NOT NULL,
        expired_at INTEGER NOT NULL,
        PRIMARY KEY(key, ordinal)
    )
    """.trimIndent(),
    """
    CREATE TABLE IF NOT EXISTS history_conversations(
        key TEXT PRIMARY KEY,
        digest TEXT NOT NULL,
        revision INTEGER NOT NULL,
        next_id INTEGER NOT NULL,
        owner_generation INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    )
    """.trimIndent(),
    """
    CREATE TABLE IF NOT EXISTS history_posts(
        key TEXT NOT NULL,
        revision INTEGER NOT NULL,
        post_id INTEGER NOT NULL,
        delta TEXT NOT NULL,
        updated_at INTEGER NOT NULL,
        PRIMARY KEY(key, revision)
    )
    """.trimIndent(),
)
