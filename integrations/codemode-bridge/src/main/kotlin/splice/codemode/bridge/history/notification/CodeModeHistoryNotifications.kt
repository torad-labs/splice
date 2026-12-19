package splice.codemode.bridge.history.notification

import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.history.CodeModeUpstreamLedger

/** Appends accepted input to the same branch cursor that captures new model requests. */
internal class CodeModeHistoryNotifications(private val ledger: CodeModeUpstreamLedger) {
    fun inject(context: CodeModeRunContext, record: CodeModeRecord) = synchronized(context.postPosition.monitor) {
        context.postId?.let { ledger.inject(context.key, it, record) }
    }
}
