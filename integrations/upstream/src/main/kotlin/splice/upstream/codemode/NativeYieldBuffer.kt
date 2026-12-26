package splice.upstream.codemode

import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicReference

// why: after discarding a stale Yielded produced while a client tool was running, a tiny caller budget
// such as yield_time_ms=1 can expire before V8 processes the just-delivered CompleteToolCall result.
public const val NATIVE_POST_CALLBACK_MIN_OBSERVE_MS: Long = 250L

/** Preserves drained content, text and host duration when a stale pre-callback yield is absorbed. */
public class NativeYieldBuffer {
    private val pending = AtomicReference<CodeModeStep.Yielded?>()

    public fun append(step: CodeModeStep.Yielded) {
        pending.updateAndGet { combine(it, step) }
    }

    /** Calls and notifications can intervene before the host produces the next output-bearing step. */
    public fun drainInto(step: CodeModeStep): CodeModeStep = when (step) {
        is CodeModeStep.Yielded -> combine(pending.getAndSet(null), step)
        is CodeModeStep.Completed -> pending.getAndSet(null)?.let { prefix ->
            step.copy(
                output = joinText(prefix.output, step.output),
                content = joinContent(prefix.output, prefix.content, step.output, step.content),
                timing = mergeTiming(prefix.timing, step.timing),
            )
        } ?: step
        is CodeModeStep.Calls, is CodeModeStep.Notified, is CodeModeStep.WaitingForResults -> step
    }

    private fun combine(first: CodeModeStep.Yielded?, second: CodeModeStep.Yielded): CodeModeStep.Yielded {
        if (first == null) return second
        return second.copy(
            output = joinText(first.output, second.output),
            content = joinContent(first.output, first.content, second.output, second.content),
            timing = mergeTiming(first.timing, second.timing),
        )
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
