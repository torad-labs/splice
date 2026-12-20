// NEW: W3-SQLite trial — classifies SQLite failures into the existing Code Mode storage fault vocabulary.
package splice.codemode.bridge.state.repository

import org.sqlite.SQLiteException
import splice.codemode.bridge.CodeModePersistenceException
import splice.codemode.bridge.CodeModeStorageException
import splice.codemode.bridge.CodeModeStorageOperation
import splice.codemode.bridge.CodeModeStorageProblem
import java.io.IOException
import java.sql.SQLException

/** Trial-level classification so tests and operators can tell busy, full, corrupt and access refusals apart. */
internal enum class SqliteFailureKind {
    BUSY,
    DISK_FULL,
    CORRUPT,
    ACCESS,
    IO,
    INVALID,
    LIMIT,
}

/** A classified SQLite refusal. Callers translate it to [CodeModePersistenceException] at the existing boundary. */
internal class CodeModeSqliteException(
    val kind: SqliteFailureKind,
    val sqliteCode: Int,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    fun asPersistence(
        operation: CodeModeStorageOperation = CodeModeStorageOperation.SAVE,
    ): CodeModePersistenceException =
        when (kind) {
            SqliteFailureKind.CORRUPT -> CodeModePersistenceException(
                CodeModeStorageException.Invalid(CodeModeStorageProblem.DECODE, this),
                diskFull = false,
                operation = operation,
            )
            SqliteFailureKind.ACCESS -> CodeModePersistenceException(
                CodeModeStorageException.Access(),
                diskFull = false,
                operation = operation,
            )
            SqliteFailureKind.INVALID -> CodeModePersistenceException(
                CodeModeStorageException.Invalid(CodeModeStorageProblem.INVALID_REVISION, this),
                diskFull = false,
                operation = operation,
            )
            SqliteFailureKind.DISK_FULL -> CodeModePersistenceException(this, diskFull = true, operation = operation)
            SqliteFailureKind.LIMIT -> CodeModePersistenceException(this, diskFull = false, operation = operation)
            SqliteFailureKind.BUSY, SqliteFailureKind.IO ->
                CodeModePersistenceException(this, diskFull = false, operation = operation)
        }
}

/** Maps SQLite primary result codes to the trial's failure classes. */
internal class SqliteFailureClassifier {
    fun classify(error: SQLException): CodeModeSqliteException {
        val code = primaryCode(error)
        val kind = kindOf(code)
        val message = error.message ?: "SQLite error $code"
        return CodeModeSqliteException(kind, code, message, error)
    }

    private fun primaryCode(error: SQLException): Int {
        var current: Throwable? = error
        while (current != null) {
            val explicit = (current as? SQLiteException)?.resultCode?.code
            if (explicit != null) return explicit and PRIMARY_MASK
            current = current.cause
        }
        var code = error.errorCode
        current = error.cause
        while (code == 0 && current != null) {
            if (current is SQLException) code = current.errorCode
            current = current.cause
        }
        return code and PRIMARY_MASK
    }

    private fun kindOf(code: Int): SqliteFailureKind = when (code) {
        SQLITE_BUSY, SQLITE_LOCKED -> SqliteFailureKind.BUSY
        SQLITE_FULL -> SqliteFailureKind.DISK_FULL
        SQLITE_CORRUPT, SQLITE_NOTADB -> SqliteFailureKind.CORRUPT
        SQLITE_PERM, SQLITE_READONLY, SQLITE_AUTH, SQLITE_CANTOPEN -> SqliteFailureKind.ACCESS
        SQLITE_IOERR -> SqliteFailureKind.IO
        SQLITE_MISUSE, SQLITE_RANGE, SQLITE_TOOBIG, SQLITE_CONSTRAINT -> SqliteFailureKind.INVALID
        else -> SqliteFailureKind.IO
    }
}

// SQLite primary result codes (not extended errors); the low byte selects the primary code.
private const val SQLITE_PERM = 3 // Primary code for permission and authorization refusals.
private const val SQLITE_BUSY = 5 // Primary code when another connection holds a conflicting lock.
private const val SQLITE_LOCKED = 6 // Primary code when an internal table lock conflicts.
private const val SQLITE_READONLY = 8 // Primary code when the database file is read-only.
private const val SQLITE_IOERR = 10 // Primary code for operating-system I/O failures.
private const val SQLITE_CORRUPT = 11 // Primary code when SQLite detects malformed database content.
private const val SQLITE_FULL = 13 // Primary code when the disk or quota is exhausted.
private const val SQLITE_CANTOPEN = 14 // Primary code when SQLite cannot open the database file.
private const val SQLITE_TOOBIG = 18 // Primary code when a string or blob exceeds SQLite limits.
private const val SQLITE_CONSTRAINT = 19 // Primary code when a SQL constraint refuses the write.
private const val SQLITE_MISUSE = 21 // Primary code when the API or SQL is used incorrectly.
private const val SQLITE_AUTH = 23 // Primary code when an authorization callback denies access.
private const val SQLITE_RANGE = 25 // Primary code when a bound parameter index is out of range.
private const val SQLITE_NOTADB = 26 // Primary code when the opened file is not a SQLite database.
private const val PRIMARY_MASK = 0xFF // Low byte separating the primary code from extended bits.
