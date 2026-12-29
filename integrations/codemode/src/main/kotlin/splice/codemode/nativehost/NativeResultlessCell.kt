package splice.codemode.nativehost

import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import java.math.BigInteger

/** What every control over a cell shares: it delegates no calls, so it takes no results and holds nothing to close. */
internal abstract class NativeResultlessCell : NativeCodeModeCell {
    override suspend fun submitResults(results: List<CodeModeResult>) {
        require(results.isEmpty()) { "A native control observation has no delegated calls" }
    }

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        submitResults(results)
        return observe(DEFAULT_NATIVE_OBSERVE_MS)
    }

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep = observe(BigInteger.valueOf(yieldTimeMs))

    override fun close(): Unit = Unit
}
