// NEW: W3-SQLite trial — one guarded write's conversation key, ownership generation and clock.
package splice.codemode.bridge.state.repository

import splice.core.util.WallClock

/** Identifies the guarded write a table operation runs under. */
internal data class SqliteWriteScope(
    val key: String,
    val ownerGeneration: Long,
    val clock: WallClock,
)

// JDBC parameter and column positions at or above three, named so SQL binding carries no bare indices.
internal const val SQL_ARG_3 = 3 // JDBC one-based binding position for the third parameter or column.
internal const val SQL_ARG_4 = 4 // JDBC one-based binding position for the fourth parameter or column.
internal const val SQL_ARG_5 = 5 // JDBC one-based binding position for the fifth parameter or column.
internal const val SQL_ARG_6 = 6 // JDBC one-based binding position for the sixth parameter or column.
