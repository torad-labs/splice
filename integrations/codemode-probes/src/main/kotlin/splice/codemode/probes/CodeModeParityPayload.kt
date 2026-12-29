package splice.codemode.probes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeTiming
import java.time.Duration

internal object CodeModeParityPayload {
    fun outcome(cellId: String, step: CodeModeStep): JsonObject = buildJsonObject {
        val observation = observation(step)
        put(
            observation.kind,
            buildJsonObject {
                put("cell_id", cellId)
                put("content_items", JsonArray(observation.content))
                observation.timing?.hostDuration?.let { put("code_mode_host_duration_ns", nanos(it)) }
                if (observation.kind == "Result") {
                    observation.timing?.resultBufferedFor?.let { put("result_buffered_for_ns", nanos(it)) }
                    put(
                        "error_text",
                        (step as? CodeModeStep.Completed)?.error?.let(::JsonPrimitive) ?: JsonNull,
                    )
                }
            },
        )
    }

    private fun nanos(duration: Duration): String = duration.seconds.toBigInteger()
        .multiply(1_000_000_000L.toBigInteger()).add(duration.nano.toBigInteger()).toString()

    private data class Observation(
        val kind: String,
        val content: List<JsonObject>,
        val timing: NativeCodeModeTiming?,
    )

    private fun observation(step: CodeModeStep): Observation = when (step) {
        is CodeModeStep.Yielded -> Observation("Yielded", step.content, step.timing)
        is CodeModeStep.Completed ->
            Observation(if (step.terminated) "Terminated" else "Result", step.content, step.timing)
        is CodeModeStep.Calls, is CodeModeStep.Notified, is CodeModeStep.WaitingForResults ->
            error("Expected a native observation")
    }

    fun ok(value: JsonObject): JsonObject = buildJsonObject {
        put("status", "ok")
        put("value", value)
    }

    fun failure(message: String, errorType: String? = null): JsonObject = buildJsonObject {
        put("status", "error")
        put("message", message)
        if (errorType != null) put("errorType", errorType)
    }

    fun number(value: JsonObject, key: String, fallback: Long): Long =
        JsonScalars.str(value, key)?.toLongOrNull() ?: fallback
}
