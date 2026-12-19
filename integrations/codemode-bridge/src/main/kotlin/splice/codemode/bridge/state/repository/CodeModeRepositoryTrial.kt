// NEW: W3-SQLite trial — selectable file/SQLite repository opener and scoped use closures. Production
// wiring keeps its existing default and never calls this selector until the trial is accepted.
package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeStateLocation
import splice.core.util.LogSink

/** A scoped operation over the SQLite trial repository. */
internal fun interface SqliteTrialUse<T> {
    fun apply(repository: CodeModeSqliteTrialRepository): T
}

/** A scoped operation over a durable repository (the file adapter or SQLite). */
internal fun interface DurableRepositoryUse<T> {
    fun apply(repository: CodeModeDurableRepository): T
}

internal class CodeModeRepositoryTrial(
    private val json: Json,
    private val log: LogSink = LogSink {},
) {
    fun open(
        kind: CodeModeRepositoryKind,
        location: CodeModeStateLocation,
        options: SqliteRepositoryOptions = SqliteRepositoryOptions(),
    ): CodeModeDurableRepository = when (kind) {
        CodeModeRepositoryKind.FILE -> FileCodeModeRepository(location, json, log)
        CodeModeRepositoryKind.SQLITE -> SqliteCodeModeRepository(location, json, log, options)
    }

    fun <T> useSqlite(
        location: CodeModeStateLocation,
        options: SqliteRepositoryOptions = SqliteRepositoryOptions(),
        block: SqliteTrialUse<T>,
    ): T {
        val repository = SqliteCodeModeRepository(location, json, log, options)
        try {
            return block.apply(repository)
        } finally {
            repository.close()
        }
    }

    fun <T> useFile(location: CodeModeStateLocation, block: DurableRepositoryUse<T>): T {
        val repository = FileCodeModeRepository(location, json, log)
        try {
            return block.apply(repository)
        } finally {
            repository.close()
        }
    }
}
