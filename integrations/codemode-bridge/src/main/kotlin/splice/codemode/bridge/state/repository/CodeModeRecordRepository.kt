package splice.codemode.bridge.state.repository

import splice.codemode.bridge.CodeModeRecordState
import java.util.concurrent.atomic.AtomicReference

/** One live row. The registry's conversation lock orders multi-record decisions and journal commits.
 * Only pure value replacements run in the CAS loop; I/O, leases and billing stay outside it. */
internal class CodeModeRecordRepository(initial: CodeModeRecordState) {
    private val row = AtomicReference(initial)
    val current: CodeModeRecordState get() = row.get()

    fun replace(prior: CodeModeRecordState, next: CodeModeRecordState): Boolean {
        require(next.id == prior.id && next.key == prior.key) { "record transition changed identity" }
        return row.compareAndSet(prior, next.copy(revision = prior.revision + 1))
    }
}
