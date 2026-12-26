package splice.server.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.server.StreamEdit
import splice.core.server.StreamRefusal
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
private const val CHAT_DELTA = "delta"
private const val CHAT_INDEX = "index"
private const val CHAT_SSE_DATA = "data:"
private const val CHAT_SSE_DONE = "[DONE]"

// One budget for all unresolved calls, not a fresh allocation for every index the provider invents.
private const val PENDING_LIMIT = 64 * 1024

// Bound independent call slots even when a stream sends no argument bytes.
private const val CALL_LIMIT = 1024

/** Only the tool part of a delta waits. Other choices, text and the provider's usage edit stay live. */
internal class OpenAiToolStream(
    private val policy: OpenAiToolCalls,
    private val prior: StreamEdit?,
) : StreamEdit {
    private val choices = mutableMapOf<Int, Choice>()
    private val output = mutableListOf<String>()
    private var heldBytes = 0L
    private var slots = 0
    private var stopped: StreamRefusal? = null
    override val refusal: StreamRefusal? get() = stopped ?: prior?.refusal

    override fun event(event: String): String? {
        val edited = if (prior == null) event else prior.event(event) ?: return null
        val data = edited.lineSequence().filter { it.startsWith(CHAT_SSE_DATA) }
            .joinToString("\n") { it.removePrefix(CHAT_SSE_DATA).trim() }
        return when {
            data.isEmpty() -> edited
            data == CHAT_SSE_DONE -> finish(edited)
            else -> frame(edited, JsonScalars.strictObjectOrNull(Json, data))
        }
    }

    override fun ending(): String? = finish(prior?.ending())

    private fun finish(last: String?): String? {
        choices.values.forEach { it.finish() }
        last?.let(output::add)
        return drain()
    }

    private fun drain(): String? {
        val result = if (refusal == null && output.isNotEmpty()) output.joinToString("\n\n") else null
        output.clear()
        return result
    }

    private fun frame(original: String, frame: JsonObject?): String? {
        if (frame == null) {
            abort("Invalid Chat stream frame")
            return null
        }
        val entries = frame[CHAT_CHOICES] as? JsonArray ?: return original
        val remaining = entries.mapIndexedNotNull { position, entry -> edit(frame, entry, position) }
        val carriesUsage = entries.isEmpty() || "usage" in frame
        if (remaining.isNotEmpty() || carriesUsage) {
            output += if (remaining == entries) {
                original
            } else {
                "$CHAT_SSE_DATA " + JsonWire.string(JsonObject(frame + (CHAT_CHOICES to JsonArray(remaining))))
            }
        }
        return drain()
    }

    private fun edit(frame: JsonObject, entry: JsonElement, position: Int): JsonElement? {
        val choice = entry as? JsonObject ?: return entry
        val index = JsonScalars.int(choice, CHAT_INDEX) ?: position
        val message = choice["message"] as? JsonObject
        if (message != null && hasTools(message)) abort("Expected a Chat tool delta")
        val delta = (choice[CHAT_DELTA] as? JsonObject)?.takeIf(::hasTools)
        val state = if (delta == null) choices[index] else choices.getOrPut(index) { Choice() }
        return if (state == null) choice else state.edit(frame, choice, delta)
    }

    private fun hasTools(delta: JsonObject): Boolean {
        val tools = delta[TOOL_CALLS]
        val legacy = delta[CHAT_FUNCTION_CALL]
        val modern = if (tools is JsonArray) tools.isNotEmpty() else tools != null && tools !is JsonNull
        return modern || (legacy != null && legacy !is JsonNull)
    }

    private fun abort(message: String) {
        val error = JsonObject(
            mapOf(
                "message" to JsonPrimitive(message),
                "type" to JsonPrimitive("invalid_request_error"),
                "code" to JsonPrimitive("tool_policy_disallowed"),
            ),
        )
        val event = "$CHAT_SSE_DATA " + JsonWire.string(JsonObject(mapOf("error" to error)))
        stopped = StreamRefusal(HttpStatus.FORBIDDEN, event)
    }

    private inner class Choice {
        // Legacy function_call has its own slot, distinct from tool_calls[0].
        private val tools = mutableMapOf<Int?, Slot>()

        fun edit(frame: JsonObject, choice: JsonObject, delta: JsonObject?): JsonObject? {
            val rest = if (delta == null) choice else split(frame, choice, delta)
            if (JsonScalars.str(choice, FINISH_REASON) != null) {
                finish()
                return policy.finish(rest, tools.values.any { it.allowed == true })
            }
            return rest.takeIf { delta == null }
        }

        private fun split(frame: JsonObject, choice: JsonObject, delta: JsonObject): JsonObject {
            val chunk = Chunk(frame, choice)
            val plain = delta - TOOL_CALLS - CHAT_FUNCTION_CALL
            if (plain.isNotEmpty()) output.add(chunk.event(JsonObject(plain)))
            val calls = delta[TOOL_CALLS]
            if (calls is JsonArray) {
                calls.forEachIndexed { position, tool ->
                    add(JsonScalars.int(tool as? JsonObject, CHAT_INDEX) ?: position, tool, chunk)
                }
            } else if (calls != null && calls !is JsonNull) {
                abort("Invalid Chat tool calls")
            }
            delta[CHAT_FUNCTION_CALL]?.takeUnless { it is JsonNull }?.let { add(null, it, chunk) }
            return JsonObject(choice + (CHAT_DELTA to JsonObject(emptyMap())))
        }

        private fun add(index: Int?, tool: JsonElement, chunk: Chunk) {
            if (stopped != null) return
            if (index !in tools) slots++
            if (tool !is JsonObject || slots > CALL_LIMIT) {
                abort("Invalid or excessive Chat tool calls")
                return
            }
            tools.getOrPut(index) { Slot() }.append(tool, chunk, index)
        }

        fun finish() {
            tools.values.forEach { it.resolve() }
        }
    }

    private inner class Slot {
        private val names = mutableMapOf<Int, StringBuilder>()
        private val pending = mutableListOf<String>()
        private var bytes = 0L
        private var first: Chunk? = null
        var allowed: Boolean? = null
            private set

        private var resolvedName: String? = null

        fun append(tool: JsonObject, chunk: Chunk, index: Int?) {
            if (allowed == false) return
            val delta = appendNames(tool)
            if (stopped != null) return
            if (allowed == null && first == null) first = chunk
            // An empty arguments string is a common placeholder, not the end of a split name.
            if (names.isNotEmpty() && argumentsStarted(tool)) resolve()
            val part = if (index == null) CHAT_FUNCTION_CALL to delta else TOOL_CALLS to JsonArray(listOf(delta))
            emitOrHold(chunk.event(part))
        }

        // Clients concatenate name deltas too. Strip only the repeated field, preserving arguments and IDs.
        private fun appendNames(tool: JsonObject): JsonObject {
            var delta = tool
            policy.names(tool).forEachIndexed { alias, value ->
                when {
                    value.isEmpty() -> Unit
                    value.contentEquals(resolvedName ?: names[alias]) -> delta = policy.withoutName(delta, alias)
                    allowed == true -> abort("Chat tool name changed after arguments")
                    else -> names.getOrPut(alias) { StringBuilder() }.append(value)
                }
            }
            return delta
        }

        private fun argumentsStarted(tool: JsonObject): Boolean =
            listOfNotNull(tool["function"] as? JsonObject, tool["custom"] as? JsonObject, tool).any {
                JsonScalars.strIfString(it["arguments"]).isNotEmpty() ||
                    JsonScalars.strIfString(it["input"]).isNotEmpty()
            }

        private fun emitOrHold(event: String) {
            when (allowed) {
                true -> output.add(event)
                false -> Unit
                null -> {
                    val size = JsonWire.byteSize(event)
                    heldBytes += size
                    bytes += size
                    if (heldBytes > PENDING_LIMIT) {
                        abort("Chat tool name exceeded the buffer limit")
                    } else {
                        pending += event
                    }
                }
            }
        }

        fun resolve() {
            val chunk = first ?: return
            val complete = names.values.map { it.toString() }
            val notice = policy.denial(complete)
            allowed = notice == null
            if (notice == null) resolvedName = complete.first()
            when {
                notice == null -> output.addAll(pending)
                policy.refuses -> abort("Tool call is disallowed by active session tool-surface policy.")
                else -> output.add(chunk.event("content" to JsonPrimitive(notice)))
            }
            heldBytes -= bytes
            pending.clear()
            names.clear()
            first = null
        }
    }

    /** Preserve provider metadata, but never duplicate usage or carry another choice's unexamined delta. */
    private class Chunk(frame: JsonObject, choice: JsonObject) {
        private val envelope = frame - CHAT_CHOICES - "usage"
        private val identity = choice.filterKeys { it == CHAT_INDEX } + (FINISH_REASON to JsonNull)

        fun event(part: Pair<String, JsonElement>): String = event(JsonObject(mapOf(part)))

        fun event(delta: JsonObject): String {
            val single = JsonObject(identity + (CHAT_DELTA to delta))
            val frame = JsonObject(envelope + (CHAT_CHOICES to JsonArray(listOf(single))))
            return "$CHAT_SSE_DATA " + JsonWire.string(frame)
        }
    }
}
