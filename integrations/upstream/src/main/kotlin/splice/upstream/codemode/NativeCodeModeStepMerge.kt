package splice.upstream.codemode

import kotlinx.serialization.json.JsonObject

// why: after discarding a stale Yielded produced while a client tool was running, a tiny caller budget
// such as yield_time_ms=1 can expire before V8 processes the just-delivered CompleteToolCall result.
public const val NATIVE_POST_CALLBACK_MIN_OBSERVE_MS: Long = 250L

/** Preserves drained content, text and host duration when a stale pre-callback yield is absorbed. */
public object NativeCodeModeStepMerge {
    public fun combine(first: CodeModeStep.Yielded?, second: CodeModeStep.Yielded): CodeModeStep.Yielded {
        if (first == null) return second
        return second.copy(
            output = joinText(first.output, second.output),
            content = joinContent(first.output, first.content, second.output, second.content),
            timing = mergeTiming(first.timing, second.timing),
        )
    }

    public fun prepend(prefix: CodeModeStep.Yielded?, step: CodeModeStep): CodeModeStep {
        if (prefix == null) return step
        return when (step) {
            is CodeModeStep.Yielded -> combine(prefix, step)
            is CodeModeStep.Completed -> step.copy(
                output = joinText(prefix.output, step.output),
                content = joinContent(prefix.output, prefix.content, step.output, step.content),
                timing = mergeTiming(prefix.timing, step.timing),
            )
            is CodeModeStep.Calls, is CodeModeStep.Notified, is CodeModeStep.WaitingForResults -> step
        }
    }

    private fun joinText(first: String, second: String): String = when {
        first.isEmpty() -> second
        second.isEmpty() -> first
        else -> "$first\n$second"
    }

    private fun joinContent(
        firstOutput: String,
        firstContent: List<JsonObject>,
        secondOutput: String,
        secondContent: List<JsonObject>,
    ): List<JsonObject> {
        if (firstContent.isEmpty() && secondContent.isEmpty()) return emptyList()
        val left = firstContent.ifEmpty { textItems(firstOutput) }
        val right = secondContent.ifEmpty { textItems(secondOutput) }
        return left + right
    }

    private fun textItems(output: String): List<JsonObject> =
        output.takeIf(String::isNotEmpty)?.let { listOf(NativeCodeModeOutput.textItem(it)) }.orEmpty()

    private fun mergeTiming(
        first: NativeCodeModeTiming?,
        second: NativeCodeModeTiming?,
    ): NativeCodeModeTiming? {
        if (first == null) return second
        if (second == null) return first
        val host = when {
            first.hostDuration == null -> second.hostDuration
            second.hostDuration == null -> first.hostDuration
            else -> first.hostDuration.plus(second.hostDuration)
        }
        return NativeCodeModeTiming(
            hostDuration = host,
            resultBufferedFor = second.resultBufferedFor,
        )
    }
}
