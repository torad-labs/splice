// NEW: W3-SQLite trial — CodeModeKeptStore adapter over the SQLite trial repository for Settings/census/trim/clear.
package splice.codemode.bridge.state.repository

import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.codemode.bridge.state.kept.CodeModeKeptStore

/** Supplies the conversations a running head currently protects from a trim or clear. */
internal fun interface SqliteCodeActiveKeys {
    operator fun invoke(): Set<String>
}

/** Live maintenance surface over an open SQLite trial repository, sparing active and held conversations. */
internal class SqliteCodeModeKeptStore(
    private val repository: CodeModeSqliteTrialRepository,
    private val protectedKeys: SqliteCodeActiveKeys = SqliteCodeActiveKeys { emptySet() },
) : CodeModeKeptStore {
    override fun census(): CodeModeKeptCensus = repository.census()

    override fun trimBefore(beforeMs: Long) {
        repository.trimBefore(beforeMs, protectedKeys())
    }

    override fun clear() {
        repository.clear(protectedKeys())
    }
}
