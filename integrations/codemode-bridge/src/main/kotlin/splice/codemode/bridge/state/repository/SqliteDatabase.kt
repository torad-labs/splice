// NEW: W3-SQLite trial — one per-head WAL database with FULL sync, short BEGIN IMMEDIATE writes,
// bounded busy handling, owner-only storage, and online backup through SQLite's own backup API.
package splice.codemode.bridge.state.repository

import org.sqlite.SQLiteConfig
import splice.codemode.bridge.CodeModeStateLocation
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One guarded database read. */
internal fun interface SqliteRead<T> {
    fun apply(connection: Connection): T
}

/** One guarded BEGIN IMMEDIATE database write. */
internal fun interface SqliteWrite<T> {
    fun apply(connection: Connection): T
}

/** Trial options; production defaults keep a bounded busy wait and injectable clock for deterministic tests. */
internal data class SqliteRepositoryOptions(
    val busyTimeoutMs: Int = DEFAULT_BUSY_TIMEOUT_MS,
    val busyAttempts: Int = DEFAULT_BUSY_ATTEMPTS,
    val busyRetryDelayMs: Long = DEFAULT_BUSY_RETRY_DELAY_MS,
    val pageLimit: Int? = null,
    val clock: WallClock = WallClock { System.currentTimeMillis() },
)

internal class SqliteDatabase(
    val location: CodeModeStateLocation,
    private val log: LogSink,
    private val options: SqliteRepositoryOptions,
) : AutoCloseable {
    private val dir = location.dir
    private val dbFile = dir.resolve(SQLITE_DB_FILE)
    private val tempDir = dir.resolve(SQLITE_TEMP_DIR)
    private val classifier = SqliteFailureClassifier()
    private val files = SqliteCodeModeFiles()
    private val sql = SqliteCodeModeSql()
    private val schema = SqliteCodeModeSchema(sql)
    private val lock = ReentrantLock()
    private val connection: Connection
    val holds: SqliteCodeModeHolds
    var ownerGeneration: Long = 0L
        private set

    init {
        files.ensureOwnerOnlyDirectory(dir)
        files.prepareDatabase(dbFile)
        files.ensureOwnerOnlyDirectory(tempDir)
        holds = SqliteCodeModeHolds(dir, log)
        val opened = openConnection()
        connection = opened
        var initialized = false
        try {
            write { conn -> schema.initialize(conn) }
            ownerGeneration = write { conn -> schema.allocateGeneration(conn, holds.activeDigests()) }
            options.pageLimit?.let(::applyPageLimit)
            files.tightenStorage(dir, dbFile, tempDir)
            initialized = true
        } finally {
            if (!initialized) closeAfterFailedInit(opened)
        }
    }

    fun <T> read(block: SqliteRead<T>): T = lock.withLock {
        try {
            block.apply(connection)
        } catch (error: SQLException) {
            throw classifier.classify(error)
        }
    }

    fun <T> snapshot(block: SqliteRead<T>): T = lock.withLock {
        var active = false
        try {
            sql.execute(connection, SQL_BEGIN)
            active = true
            val result = block.apply(connection)
            sql.execute(connection, SQL_COMMIT)
            active = false
            result
        } catch (error: SQLException) {
            if (active) {
                active = false
                sql.abort(connection, error)
            }
            throw classifier.classify(error)
        } finally {
            if (active) sql.rollback(connection)
        }
    }

    fun <T> write(block: SqliteWrite<T>): T = lock.withLock { writeLocked(block) }

    fun pragmas(): Map<String, String> = read { conn ->
        listOf(PRAGMA_JOURNAL, PRAGMA_SYNCHRONOUS, PRAGMA_BUSY_TIMEOUT, PRAGMA_TEMP_STORE)
            .associateWith { name -> sql.queryString(conn, "PRAGMA $name").orEmpty() }
    }

    fun engineVersion(): String = read { conn -> sql.queryString(conn, "SELECT sqlite_version()").orEmpty() }

    fun pageCount(): Int = read { conn -> sql.queryString(conn, "PRAGMA page_count")?.toIntOrNull() ?: 0 }

    fun setPageLimit(pages: Int) {
        require(pages > 0) { "page limit must be positive" }
        read { conn -> sql.execute(conn, "PRAGMA max_page_count = $pages") }
    }

    val databasePath: Path get() = dbFile

    fun backupTo(target: Path) {
        lock.withLock {
            try {
                files.tightenFile(target)
                connection.createStatement().use { statement ->
                    val escaped = sql.escape(target.toAbsolutePath().toString())
                    statement.executeUpdate("backup main to '$escaped'")
                }
                files.tightenFile(target)
                files.forceDirectory(target.toAbsolutePath().parent)
            } catch (error: SQLException) {
                throw classifier.classify(error)
            }
        }
    }

    fun integrity(): CodeModeRepositoryIntegrity = try {
        read { conn ->
            val results = sql.queryStrings(conn, "PRAGMA integrity_check")
            val ok = results.size == 1 && results.single().equals("ok", ignoreCase = true)
            CodeModeRepositoryIntegrity(ok, results.joinToString("; "))
        }
    } catch (error: CodeModeSqliteException) {
        if (error.kind != SqliteFailureKind.CORRUPT) throw error
        CodeModeRepositoryIntegrity(false, SafeFailureText.render(error))
    }

    override fun close() {
        lock.withLock {
            try {
                connection.close()
            } catch (error: SQLException) {
                throw classifier.classify(error)
            }
        }
    }

    private fun openConnection(): Connection {
        val config = SQLiteConfig()
        config.setJournalMode(SQLiteConfig.JournalMode.WAL)
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        config.setBusyTimeout(options.busyTimeoutMs)
        config.enforceForeignKeys(true)
        config.setTempStore(SQLiteConfig.TempStore.FILE)
        config.setTempStoreDirectory(tempDir.toAbsolutePath().toString())
        val opened = try {
            config.createConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}")
        } catch (error: SQLException) {
            throw classifier.classify(error)
        }
        return when (val state = verifyPragmas(opened)) {
            null -> opened
            else -> {
                try {
                    opened.close()
                } catch (closeFailure: SQLException) {
                    state.addSuppressed(closeFailure)
                }
                throw state
            }
        }
    }

    private fun verifyPragmas(opened: Connection): CodeModeSqliteException? = try {
        val journal = sql.queryString(opened, "PRAGMA $PRAGMA_JOURNAL")
        val sync = sql.queryString(opened, "PRAGMA $PRAGMA_SYNCHRONOUS")
        if (journal != "wal" || sync != "2") {
            CodeModeSqliteException(
                SqliteFailureKind.INVALID,
                0,
                "SQLite pragmas not enforced (journal_mode=$journal synchronous=$sync)",
            )
        } else {
            null
        }
    } catch (error: SQLException) {
        classifier.classify(error)
    }

    private fun applyPageLimit(pages: Int) {
        require(pages > 0) { "page limit must be positive" }
        read { conn -> sql.execute(conn, "PRAGMA max_page_count = $pages") }
    }

    private fun <T> writeLocked(block: SqliteWrite<T>): T {
        var attempt = 0
        while (true) {
            try {
                sql.execute(connection, SQL_BEGIN_IMMEDIATE)
            } catch (error: SQLException) {
                val classified = classifier.classify(error)
                if (classified.kind == SqliteFailureKind.BUSY && attempt + 1 < options.busyAttempts) {
                    attempt++
                    sql.pauseBeforeBusyRetry(options.busyRetryDelayMs)
                    continue
                }
                throw classified
            }
            return finishWrite(block)
        }
    }

    private fun <T> finishWrite(block: SqliteWrite<T>): T {
        var active = true
        val result = try {
            val value = block.apply(connection)
            sql.execute(connection, SQL_COMMIT)
            active = false
            value
        } catch (error: SQLException) {
            active = false
            sql.abort(connection, error)
            throw classifier.classify(error)
        } finally {
            if (active) sql.rollback(connection)
        }
        files.tightenStorage(dir, dbFile, tempDir)
        return result
    }

    private fun closeAfterFailedInit(opened: Connection) {
        try {
            opened.close()
        } catch (failure: SQLException) {
            log("[code-mode] sqlite open cleanup failed (${SafeFailureText.render(failure)})")
        }
    }
}

private const val SQLITE_DB_FILE = "code-mode.db"
private const val SQLITE_TEMP_DIR = "tmp"

// why: bound each SQLite busy wait so a held writer never stalls a turn.
private const val DEFAULT_BUSY_TIMEOUT_MS = 250

// why: one bounded retry tolerates a short contention burst without waiting forever.
private const val DEFAULT_BUSY_ATTEMPTS = 2
private const val DEFAULT_BUSY_RETRY_DELAY_MS = 10L // why: let the competing writer commit between bounded retries.
private const val PRAGMA_JOURNAL = "journal_mode"
private const val PRAGMA_SYNCHRONOUS = "synchronous"
private const val PRAGMA_BUSY_TIMEOUT = "busy_timeout"
private const val PRAGMA_TEMP_STORE = "temp_store"
private const val SQL_BEGIN = "BEGIN"
private const val SQL_BEGIN_IMMEDIATE = "BEGIN IMMEDIATE"
private const val SQL_COMMIT = "COMMIT"
