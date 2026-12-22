package splice.codemode.bridge.stream

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CodeModeAdvanceRequest
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeSavedImages
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.callbacks.CodexCodeModeIncrementalOutcomes
import splice.codemode.bridge.state.CodeModeWeight
import splice.core.turn.TurnOutcome
import splice.core.turn.UsageField
import splice.core.turn.noRequestUsage
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.dialect.responses.request.AssistantPhase
import splice.dialect.responses.request.ResponsesAssistantText
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeHistory
import splice.upstream.codemode.NativeCodeModeOutput

internal class CodeModeNativeSteps(
    private val registry: CodexCodeModeRegistry,
    private val wall: CodeModeNativeWallTime,
) {
    private val history = NativeCodeModeHistory()

    fun observation(cell: CodeModeCell): CodeModeNativeObservation? =
        (cell as? CodeModeNativeObservation) ?: (cell as? CodeModeStreamingCell)?.nativeObservation

    suspend fun notify(request: CodeModeAdvanceRequest, cell: CodeModeCell, step: CodeModeStep.Notified) {
        if (step.text.isBlank()) return
        val text = history.text(step.text)
        val receipt = ResponsesAssistantText.item(text, AssistantPhase.COMMENTARY)
        val callId = observation(cell)?.notificationCallId ?: request.record.origin.outerCallId
        val notification = buildJsonObject {
            put("type", "custom_tool_call_output")
            put("call_id", callId)
            put("name", "exec")
            put("output", text)
        }
        registry.changes.save(
            request.record,
            growthBytes = CodeModeWeight.STORED.json(receipt) + CodeModeWeight.STORED.json(notification),
        ) {
            it.update {
                copy(
                    deliveredOnly = deliveredOnly + receipt,
                    progress = progress.copy(nativeNotifications = progress.nativeNotifications + notification),
                )
            }
        }
        observation(cell)?.notification(text)
        request.sink.addTextBlock(text)
    }

    fun yielded(request: CodeModeAdvanceRequest, cell: CodeModeCell, step: CodeModeStep.Yielded): TurnOutcome {
        val observation = checkNotNull(observation(cell)) { "runtime yielded without a native cell owner" }
        if (request.record.progress.pending.any { it.clientId !in request.record.results }) {
            observation.defer(step)
            return CodexCodeModeIncrementalOutcomes.waitingForResults(
                registry,
                request.record,
                CodeModeStep.WaitingForResults(null),
            )
        }
        return output(request.record, step, observation)
    }

    fun output(record: CodeModeRecord, step: CodeModeStep, observation: CodeModeNativeObservation): TurnOutcome {
        val elapsed = wall.elapsed(record)
        val content = NativeCodeModeOutput.content(
            step,
            elapsed,
            observation.invocation.options.maxOutputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            observation.toolPolicy.supportsOriginal,
            NativeCodeModeOutput.FormatOptions(observation.toolPolicy.showCellOverhead, elapsed),
        )
        val output = CodeModeFunctionOutput.body(content)
        if (step is CodeModeStep.Completed) registry.changes.edit(record) { it.update { copy(nativeCompleted = true) } }
        if (step is CodeModeStep.Yielded) observation.handOff()
        registry.complete(record, JsonWire.string(output), output)
        return CodeModeLocalOutcome.success()
    }
}

/** Matches core/tools/context.rs::function_tool_response and the limit Codex records it under, before the
 *  function/custom envelope is written. */
internal object CodeModeFunctionOutput {
    private val history = NativeCodeModeHistory()

    fun body(content: List<JsonObject>): JsonElement =
        text(content.singleOrNull())?.let { JsonPrimitive(history.text(it)) }
            ?: compact(JsonArray(history.content(content)))

    /** Normalize both live and restored output before counting Responses entries. Only oversized text-only
     *  arrays use the scalar form; media and the order of nonempty text stay intact. */
    fun compact(output: JsonElement): JsonElement {
        if (output !is JsonArray) return output
        val items = CodeModeSavedImages.separate(output)
        return if (items.size <= MAX_OUTPUT_ITEMS) items else joinText(items)
    }

    private fun joinText(items: JsonArray): JsonElement {
        val joined = buildString {
            for (item in items) {
                val part = text(item) ?: return items
                if (part.isEmpty()) continue
                if (isNotEmpty()) append('\n')
                append(part)
            }
        }
        return JsonPrimitive(joined)
    }

    fun replay(item: JsonElement): JsonElement {
        if (item !is JsonObject) return item
        val type = JsonScalars.str(item, "type")
        val tool = type == "custom_tool_call_output" || type == "function_call_output"
        val field = if (tool) "output" else "content"
        val parts = item[field] as? JsonArray ?: return item
        val value = when {
            tool -> compact(parts)
            JsonScalars.str(item, "role") == "user" -> CodeModeSavedImages.separate(parts)
            else -> parts
        }
        return if (value === parts) item else JsonObject(item + (field to value))
    }

    private fun text(item: JsonElement?): String? =
        (item as? JsonObject)?.takeIf { JsonScalars.str(it, "type") == "input_text" }
            ?.let { JsonScalars.str(it, "text") }

    // why: the Responses response.create schema caps a tool's output array independently of its token count.
    private const val MAX_OUTPUT_ITEMS = 16_384
}

internal object CodeModeLocalOutcome {
    fun success(hasToolUse: Boolean = false): TurnOutcome.Success = TurnOutcome.Success(
        hasToolUse = hasToolUse,
        incomplete = false,
        usage = noRequestUsage.copy(
            origin = noRequestUsage.origin.copy(localStep = true),
            reported = UsageField.entries.toSet(),
        ),
    )
}

internal fun interface CodeModeNativeWallTime {
    fun elapsed(record: CodeModeRecord): Long
}
