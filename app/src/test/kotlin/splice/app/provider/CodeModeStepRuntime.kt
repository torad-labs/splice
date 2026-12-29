// A code-mode runtime whose every script takes the steps a test names, whatever its source says.
package splice.app.provider

import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions

internal class CodeModeStepRuntime(private val steps: List<CodeModeStep>) : NativeCodeModeLifecycle {
    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell = ScriptedCodeModeCell("steps", ArrayDeque(steps))

    override fun close() = Unit
}
