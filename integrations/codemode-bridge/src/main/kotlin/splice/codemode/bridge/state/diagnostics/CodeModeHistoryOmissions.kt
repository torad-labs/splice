// NEW: one native-history omission observer logs existing evidence and retires completed lineage after emission.
package splice.codemode.bridge.state.diagnostics

import splice.codemode.bridge.CodeModeOmission
import splice.codemode.bridge.CodeModeRewrite
import splice.core.util.LogSink

internal fun interface CodeModeNativeRetirement {
    operator fun invoke(omissions: List<CodeModeOmission>)
}

/** A rewrite's body is already built. Lifecycle changes cannot alter that request's emitted bytes. */
internal class CodeModeHistoryOmissions(
    private val log: LogSink,
    private val retireNative: CodeModeNativeRetirement,
) {
    /** Each skipped record is logged once for as long as it lives in memory; its retirement sees every omission. */
    fun observe(rewrite: CodeModeRewrite) {
        rewrite.omitted.filter { it.record.live.omissionLogged.compareAndSet(false, true) }.forEach { omission ->
            log(
                "[code-mode] history rewrite skipped record ${omission.record.id.take(CODE_MODE_RECORD_LOG_CHARS)} " +
                    "(outer ${omission.record.origin.outerCallId}): ${omission.reason}; its client calls stay in " +
                    "the history as ordinary tool calls; " +
                    CodeModeHistoryLog.context(omission.record, omission.nativeRejection),
            )
        }
        retireNative(rewrite.omitted)
    }
}
