// NEW: W3-SQLite trial — per-conversation ownership generation and `.held` handover fencing on the head DB.
package splice.codemode.bridge.state.repository

import splice.codemode.bridge.CodeModeStorageOperation

/** Applies the per-conversation hold boundary to SQLite rows without treating database locking as entitlement. */
internal class SqliteCodeHandover(
    private val db: SqliteDatabase,
    private val execution: SqliteCodeModeExecutionTable,
    private val history: SqliteCodeModeHistoryTable,
) {
    fun retire(heldKeys: Set<String>): Set<String> {
        val actuallyHeld = heldKeys.filterTo(linkedSetOf(), db.holds::take)
        val generation = db.ownerGeneration
        db.write { conn ->
            execution.releaseOwnership(conn, generation, actuallyHeld)
            history.releaseOwnership(conn, generation, actuallyHeld)
        }
        return actuallyHeld
    }

    fun adopt(key: String): Long? {
        if (db.holds.isHeldElsewhere(key)) return null
        db.holds.dropStale(key)
        val generation = db.ownerGeneration
        return db.write { conn ->
            val revision = execution.claim(conn, key, generation)
            history.claim(conn, key, generation)
            revision
        }
    }

    fun releaseHold(key: String) {
        val generation = db.ownerGeneration
        db.write { conn ->
            execution.releaseKey(conn, key, generation)
            history.releaseKey(conn, key, generation)
        }
        db.holds.release(key)
    }

    fun releaseAllForClose() {
        if (db.holds.isEmpty()) return
        val generation = db.ownerGeneration
        try {
            db.write { conn ->
                execution.releaseOwnership(conn, generation, emptySet())
                history.releaseOwnership(conn, generation, emptySet())
            }
        } catch (failure: CodeModeSqliteException) {
            throw failure.asPersistence(CodeModeStorageOperation.SAVE)
        } finally {
            db.holds.releaseAll()
        }
    }
}
