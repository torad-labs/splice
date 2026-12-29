// NEW: disposing of a cell cannot prevent the registry from persisting its record.
package splice.codemode.bridge.state

import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText

internal class CodeModeCellCleanup(private val log: LogSink) {
    fun dispose(cell: AutoCloseable?) {
        Cancellables.runCatchingBestEffort { cell?.close() }.onFailure {
            log("[code-mode] cell close failed (${SafeFailureText.render(it)})")
        }
    }
}
