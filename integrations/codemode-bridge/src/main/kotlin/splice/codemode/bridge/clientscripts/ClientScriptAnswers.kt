package splice.codemode.bridge.clientscripts

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.codemode.bridge.stream.CodeModeFunctionOutput
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.codemode.NativeCodeModeOutput

/** Ends a run: the model's exact output is saved, and the client is given its text. */
internal class ClientScriptAnswers(
    private val engine: ClientScriptEngine,
    private val outputs: ClientScriptOutputs,
    private val clock: ElapsedClock,
) {
    fun finish(run: ClientScriptRun, last: CodeModeStep): ClientScriptStep {
        val step = run.whole(last)
        val elapsed = clock() - run.startedMs
        val policy = run.turn.toolPolicy
        val options = run.invocation?.options ?: NativeCodeModeOptions()
        val content = NativeCodeModeOutput.content(
            step,
            elapsed,
            options.maxOutputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            policy.supportsOriginal,
            NativeCodeModeOutput.FormatOptions(policy.showCellOverhead, elapsed),
        )
        val cell = run.cell
        if (step is CodeModeStep.Yielded && cell != null) engine.hold(run, cell) else run.close()
        return answer(run, CodeModeFunctionOutput.body(content))
    }

    /** Ends a run whose engine gave no answer of its own. */
    fun say(run: ClientScriptRun, text: String): ClientScriptStep {
        run.close()
        return answer(run, JsonPrimitive(text))
    }

    private fun answer(run: ClientScriptRun, output: JsonElement): ClientScriptStep {
        // A stop that arrived first has already answered, in the client's words.
        run.done?.let { return ClientScriptStep(done = it) }
        outputs.save(run.call.callId, run.output(output))
        val text = text(output)
        run.done = text
        return ClientScriptStep(done = text)
    }

    /** The output as the client shows and keeps it: text alone. The model reads the saved one. */
    private fun text(output: JsonElement): String = when (output) {
        is JsonArray -> output.joinToString("\n") { item ->
            JsonScalars.str(item as? JsonObject, "text") ?: "[${JsonScalars.str(item as? JsonObject, "type")}]"
        }
        is JsonObject, is JsonPrimitive -> JsonScalars.strOrEmpty(output)
    }
}
