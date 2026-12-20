// NEW: W3-SQLite trial — exact upstream history in separate tables with independent retention and
// revision/ownership guarded appends. Each row is one immutable revision delta, replayed with the
// same identity, parent and output-replay checks as the file journal.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.durable.CodeModeHistoryDelta
import splice.codemode.bridge.history.durable.CodeModeHistoryDeltas
import splice.codemode.bridge.history.durable.CodeModeHistoryPrepared
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.stream.CodeModeFunctionOutput
import splice.core.perf.InputDigest
import java.sql.Connection

internal data class HistoryCounts(
    val conversations: Long,
    val posts: Long,
)

/** Stores authoritative history deltas independently of execution-record expiry. */
internal class SqliteCodeModeHistoryTable(json: Json) {
    private val rows = SqliteCodeModeHistoryRows(json)

    fun revisions(conn: Connection): Map<String, Long> =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT key, revision FROM history_conversations").use { rowsResult ->
                val values = mutableMapOf<String, Long>()
                while (rowsResult.next()) values[rowsResult.getString(1)] = rowsResult.getLong(2)
                values
            }
        }

    fun read(conn: Connection, key: String): CodeModeHistoryState? {
        val row = rows.historyConversation(conn, key) ?: return null
        val deltas = rows.postDeltas(conn, key)
        return replay(key, row, deltas)
    }

    fun append(
        conn: Connection,
        scope: SqliteWriteScope,
        expectedRevision: Long,
        prepared: CodeModeHistoryPrepared,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite {
        val delta = prepared.delta
        validateDelta(scope.key, delta, expectedRevision)
        if (state.key != scope.key || state.revision != delta.revision) {
            throw invalid("history state does not match appended revision ${delta.revision}")
        }
        val row = rows.historyConversation(conn, scope.key)
        ownershipWrite(row, scope.key, expectedRevision, scope.ownerGeneration)?.let { return it }
        val now = scope.clock()
        val written = writeHistoryConversation(conn, row, delta, scope, now)
        if (written != null) return written
        rows.insertPost(conn, scope.key, delta, now)
        return CodeModeRepositoryWrite.Committed(delta.revision)
    }

    fun replace(
        conn: Connection,
        scope: SqliteWriteScope,
        deltas: List<CodeModeHistoryDelta>,
        state: CodeModeHistoryState,
    ): CodeModeRepositoryWrite {
        val ordered = deltas.sortedBy(CodeModeHistoryDelta::revision)
        validateReplacement(scope.key, ordered, state)
        val row = rows.historyConversation(conn, scope.key)
        if (row != null && row.owner != scope.ownerGeneration) {
            return CodeModeRepositoryWrite.NotOwner(scope.key, scope.ownerGeneration)
        }
        rows.deletePosts(conn, scope.key)
        if (ordered.isEmpty()) {
            conn.prepareStatement("DELETE FROM history_conversations WHERE key = ?").use { statement ->
                statement.setString(1, scope.key)
                statement.executeUpdate()
            }
            return CodeModeRepositoryWrite.Committed(0L)
        }
        val now = scope.clock()
        ordered.forEach { delta -> rows.insertPost(conn, scope.key, delta, now) }
        val written = writeReplacementRow(conn, row, state, scope, now)
        if (written != null) {
            throw invalid("history ownership changed during replacement")
        }
        return CodeModeRepositoryWrite.Committed(state.revision)
    }

    fun remove(conn: Connection, key: String, ownerGeneration: Long): Boolean {
        val row = rows.historyConversation(conn, key) ?: return false
        if (row.owner != ownerGeneration) return false
        rows.deletePosts(conn, key)
        conn.prepareStatement("DELETE FROM history_conversations WHERE key = ? AND owner_generation = ?").use { st ->
            st.setString(1, key)
            st.setLong(2, ownerGeneration)
            st.executeUpdate()
        }
        return true
    }

    fun trim(conn: Connection, key: String, beforeMs: Long): Boolean {
        val row = rows.historyConversation(conn, key) ?: return false
        if (row.updatedAt >= beforeMs) return false
        rows.deletePosts(conn, key)
        conn.prepareStatement("DELETE FROM history_conversations WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeUpdate()
        }
        return true
    }

    fun counts(conn: Connection): HistoryCounts = HistoryCounts(
        conversations = rows.countRows(conn, "history_conversations"),
        posts = rows.countRows(conn, "history_posts"),
    )

    fun releaseOwnership(conn: Connection, ownerGeneration: Long, keepKeys: Set<String>): Int {
        if (keepKeys.isEmpty()) {
            return updateWithArgs(
                conn,
                "UPDATE history_conversations SET owner_generation = 0 WHERE owner_generation = ?",
                listOf(ownerGeneration),
            )
        }
        val placeholders = keepKeys.joinToString(",") { "?" }
        val sql = "UPDATE history_conversations SET owner_generation = 0 " +
            "WHERE owner_generation = ? AND key NOT IN ($placeholders)"
        return updateWithArgs(conn, sql, listOf(ownerGeneration) + keepKeys)
    }

    fun claim(conn: Connection, key: String, ownerGeneration: Long): Long {
        conn.prepareStatement("UPDATE history_conversations SET owner_generation = ? WHERE key = ?").use { st ->
            st.setLong(1, ownerGeneration)
            st.setString(2, key)
            st.executeUpdate()
        }
        return rows.historyConversation(conn, key)?.revision ?: 0L
    }

    fun releaseKey(conn: Connection, key: String, ownerGeneration: Long): Boolean =
        updateWithArgs(
            conn,
            "UPDATE history_conversations SET owner_generation = 0 WHERE key = ? AND owner_generation = ?",
            listOf(key, ownerGeneration),
        ) > 0

    private fun validateDelta(key: String, delta: CodeModeHistoryDelta, expectedRevision: Long) {
        requireValid(delta.version == 1 && delta.key == key, "history delta identity does not match")
        requireValid(
            delta.revision == expectedRevision + 1L,
            "history delta revision does not match expected ${expectedRevision + 1L}",
        )
        requireValid(delta.post.id > 0 && delta.nextId > delta.post.id, "history delta has invalid post identity")
    }

    private fun validateReplacement(
        key: String,
        ordered: List<CodeModeHistoryDelta>,
        state: CodeModeHistoryState,
    ) {
        requireValid(state.key == key, "history replacement key does not match")
        requireValid(state.revision == ordered.size.toLong(), "history replacement state does not match its revisions")
        ordered.forEachIndexed { index, delta ->
            requireValid(delta.version == 1 && delta.key == key, "history replacement identity is invalid")
            requireValid(delta.revision == index + 1L, "history replacement revisions are not contiguous")
        }
    }

    private fun ownershipWrite(
        row: HistoryConversationRow?,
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

    private fun writeHistoryConversation(
        conn: Connection,
        row: HistoryConversationRow?,
        delta: CodeModeHistoryDelta,
        scope: SqliteWriteScope,
        now: Long,
    ): CodeModeRepositoryWrite? {
        if (row == null) {
            val inserted = conn.prepareStatement(
                "INSERT INTO history_conversations(key, digest, revision, next_id, owner_generation, updated_at) " +
                    "VALUES(?,?,?,?,?,?)",
            ).use { statement ->
                statement.setString(1, scope.key)
                statement.setString(2, InputDigest.hex(scope.key))
                statement.setLong(SQL_ARG_3, delta.revision)
                statement.setLong(SQL_ARG_4, delta.nextId)
                statement.setLong(SQL_ARG_5, scope.ownerGeneration)
                statement.setLong(SQL_ARG_6, now)
                statement.executeUpdate()
            }
            return if (inserted == 1) null else recheck(conn, scope.key, 0L, scope.ownerGeneration)
        }
        val sql = "UPDATE history_conversations SET revision = ?, next_id = ?, updated_at = ? " +
            "WHERE key = ? AND revision = ? AND owner_generation = ?"
        val updated = conn.prepareStatement(sql).use { statement ->
            statement.setLong(1, delta.revision)
            statement.setLong(2, delta.nextId)
            statement.setLong(SQL_ARG_3, now)
            statement.setString(SQL_ARG_4, scope.key)
            statement.setLong(SQL_ARG_5, row.revision)
            statement.setLong(SQL_ARG_6, scope.ownerGeneration)
            statement.executeUpdate()
        }
        return if (updated == 1) null else recheck(conn, scope.key, row.revision, scope.ownerGeneration)
    }

    private fun writeReplacementRow(
        conn: Connection,
        row: HistoryConversationRow?,
        state: CodeModeHistoryState,
        scope: SqliteWriteScope,
        now: Long,
    ): CodeModeRepositoryWrite? {
        if (row == null) {
            conn.prepareStatement(
                "INSERT INTO history_conversations(key, digest, revision, next_id, owner_generation, updated_at) " +
                    "VALUES(?,?,?,?,?,?)",
            ).use { statement ->
                statement.setString(1, scope.key)
                statement.setString(2, InputDigest.hex(scope.key))
                statement.setLong(SQL_ARG_3, state.revision)
                statement.setLong(SQL_ARG_4, state.nextId)
                statement.setLong(SQL_ARG_5, scope.ownerGeneration)
                statement.setLong(SQL_ARG_6, now)
                statement.executeUpdate()
            }
            return null
        }
        val updated = conn.prepareStatement(
            "UPDATE history_conversations SET revision = ?, next_id = ?, updated_at = ? " +
                "WHERE key = ? AND owner_generation = ?",
        ).use { statement ->
            statement.setLong(1, state.revision)
            statement.setLong(2, state.nextId)
            statement.setLong(SQL_ARG_3, now)
            statement.setString(SQL_ARG_4, scope.key)
            statement.setLong(SQL_ARG_5, scope.ownerGeneration)
            statement.executeUpdate()
        }
        return if (updated == 1) null else CodeModeRepositoryWrite.NotOwner(scope.key, scope.ownerGeneration)
    }

    private fun recheck(
        conn: Connection,
        key: String,
        expectedRevision: Long,
        ownerGeneration: Long,
    ): CodeModeRepositoryWrite {
        val current = rows.historyConversation(conn, key)
            ?: return CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, 0L)
        return if (current.owner != ownerGeneration) {
            CodeModeRepositoryWrite.NotOwner(key, ownerGeneration)
        } else {
            CodeModeRepositoryWrite.RevisionConflict(key, expectedRevision, current.revision)
        }
    }

    private fun replay(key: String, row: HistoryConversationRow, texts: List<String>): CodeModeHistoryState {
        val byRevision = mutableMapOf<Long, CodeModeLedgerEntry>()
        val posts = mutableMapOf<Long, CodeModeLedgerEntry>()
        var revision = 0L
        var nextId = 1L
        var memoryBytes = 0L
        for (text in texts) {
            val delta = rows.decodeDelta(text)
            requireValid(
                delta.version == 1 && delta.key == key && delta.revision == revision + 1L,
                "history revision identity is invalid at ${delta.revision}",
            )
            val post = delta.post
            requireValid(
                post.id > 0 && delta.nextId > post.id && delta.nextId >= nextId,
                "history post identity is not monotonic at ${delta.revision}",
            )
            val parent = post.base?.let { base -> parentEntry(base, byRevision) }
            val sent = post.sent.copy(items = post.sent.items.map(CodeModeFunctionOutput::replay))
            val restored = delta.copy(post = post.copy(sent = sent))
            val entry = applyReplay(restored, parent)
            byRevision[delta.revision] = entry
            posts[entry.id] = entry
            revision = delta.revision
            nextId = delta.nextId
            memoryBytes += CodeModeHistoryDeltas.weight(restored)
        }
        requireValid(
            revision == row.revision && nextId == row.nextId,
            "history rows do not match their conversation revision",
        )
        return CodeModeHistoryState(
            key,
            posts.values.sortedByDescending(CodeModeLedgerEntry::id),
            nextId,
            revision = revision,
            memoryBytes = memoryBytes,
        )
    }

    private fun requireValid(condition: Boolean, message: String) {
        if (!condition) throw invalid(message)
    }

    private fun parentEntry(base: Long, byRevision: Map<Long, CodeModeLedgerEntry>): CodeModeLedgerEntry =
        byRevision[base] ?: throw invalid("history parent $base is absent")

    private fun applyReplay(restored: CodeModeHistoryDelta, parent: CodeModeLedgerEntry?): CodeModeLedgerEntry = try {
        CodeModeHistoryDeltas.apply(restored, parent)
    } catch (failure: IllegalArgumentException) {
        throw CodeModeSqliteException(
            SqliteFailureKind.INVALID,
            0,
            "history revision cannot be applied",
            failure,
        )
    }

    private fun updateWithArgs(conn: Connection, sql: String, args: List<Any>): Int =
        conn.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                when (value) {
                    is String -> statement.setString(index + 1, value)
                    is Long -> statement.setLong(index + 1, value)
                    else -> throw invalid("unsupported history SQL bind type")
                }
            }
            statement.executeUpdate()
        }

    private fun invalid(message: String): CodeModeSqliteException =
        CodeModeSqliteException(SqliteFailureKind.INVALID, 0, message)
}
