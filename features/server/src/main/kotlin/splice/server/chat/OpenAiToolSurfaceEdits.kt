package splice.server.chat

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.server.WholeAnswer
import splice.core.server.WholeEdit
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfaceEventTee
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.relay.ChatAsk
internal const val TOOL_CALLS = "tool_calls"
internal const val CHAT_FUNCTION_CALL = "function_call"
internal const val FINISH_REASON = "finish_reason"
internal const val CHAT_CHOICES = "choices"

/** The provider still reads every original frame, even when the client cannot receive it. */
internal class OpenAiToolSurfaceEdits(private val surface: ActiveToolSurface) {
    suspend fun apply(call: ApplicationCall, voice: RefusalVoice, ask: ChatAsk): ChatAsk? {
        val raw = JsonScalars.objectOrNull(Json, ask.body.decodeToString())
        if (raw == null) {
            voice.refuse(call, HttpStatus.BAD_REQUEST, "expected a Chat request object")
            return null
        }
        // ActiveToolSurface reports both counts when shaping, including for a refused forced choice.
        val active = if (ask.lifecycle == null) {
            surface
        } else {
            surface.copy(
                events = ToolSurfaceEventTee(surface.events, ask.lifecycle),
            )
        }
        return when (val outcome = active.shapeOpenAiChatRequest(raw)) {
            is ToolShapeOutcome.Refused -> {
                voice.refuse(call, HttpStatus.BAD_REQUEST, outcome.reason)
                null
            }
            is ToolShapeOutcome.Shaped -> {
                val calls = OpenAiToolCalls(active)
                ask.copy(
                    body = Json.encodeToString(JsonObject.serializer(), outcome.request).encodeToByteArray(),
                    stream = OpenAiToolStream(calls, ask.stream),
                    whole = OpenAiToolAnswer(calls, ask.whole),
                )
            }
        }
    }
}

/** One policy decision per complete name, independent of the wire spelling. */
internal class OpenAiToolCalls(private val surface: ActiveToolSurface) {
    val refuses = surface.policy.disallowedCallMode == DisallowedToolCallMode.REFUSE

    // Keep aliases separate across deltas. Fragments from different fields must never form one allowed name.
    private val aliases = listOf("function", "custom", null)

    fun names(call: JsonObject): List<String> = aliases.map { key ->
        val part = if (key == null) call else call[key] as? JsonObject
        JsonScalars.strIfString(part?.get("name"))
    }

    fun withoutName(call: JsonObject, alias: Int): JsonObject {
        val key = aliases[alias] ?: return JsonObject(call - "name")
        val part = call[key] as? JsonObject ?: return call
        return JsonObject(call + (key to JsonObject(part - "name")))
    }

    fun denial(names: List<String>): String? {
        val name = names.filter(String::isNotEmpty).distinct().singleOrNull()
        if (!name.isNullOrBlank() && surface.policy.isToolAllowed(name)) return null
        surface.events?.onDisallowedToolCall(surface.policy.disallowedCallMode)
        return "[tool_policy_error] Tool '${name.orEmpty()}' is disallowed by active session tool-surface policy."
    }

    fun finish(choice: JsonObject, kept: Boolean): JsonObject =
        when (JsonScalars.str(choice, FINISH_REASON)) {
            TOOL_CALLS, CHAT_FUNCTION_CALL ->
                if (kept) choice else JsonObject(choice + (FINISH_REASON to JsonPrimitive("stop")))
            else -> choice
        }
}

private class OpenAiToolAnswer(
    private val calls: OpenAiToolCalls,
    private val prior: WholeEdit?,
) : WholeEdit {
    override fun read(body: ByteArray): WholeAnswer {
        val answer = prior?.read(body) ?: WholeAnswer.Given(body)
        if (answer !is WholeAnswer.Given) return answer
        val frame = JsonScalars.strictObjectOrNull(Json, answer.body.decodeToString())
            ?: return WholeAnswer.Refused(HttpStatus.BAD_GATEWAY, "invalid Chat response")
        return inspect(frame, answer)
    }

    private fun inspect(frame: JsonObject, answer: WholeAnswer.Given): WholeAnswer {
        val choices = frame[CHAT_CHOICES] as? JsonArray ?: return answer
        val denied = mutableListOf<String>()
        val edited = choices.map { if (it is JsonObject) choice(it, denied) else it }
        return when {
            denied.isEmpty() -> answer
            calls.refuses -> WholeAnswer.Refused(HttpStatus.FORBIDDEN, denied.first())
            else -> WholeAnswer.Given(JsonWire.bytes(JsonObject(frame + (CHAT_CHOICES to JsonArray(edited)))))
        }
    }

    private fun choice(choice: JsonObject, denied: MutableList<String>): JsonObject {
        val message = choice["message"] as? JsonObject ?: return choice
        val notices = mutableListOf<String>()
        val tools = (message[TOOL_CALLS] as? JsonArray).orEmpty().filter { permitted(it, notices) }
        val legacy = message[CHAT_FUNCTION_CALL]?.takeUnless { it is JsonNull }
        val keepLegacy = legacy != null && permitted(legacy, notices)
        if (notices.isEmpty()) return choice
        denied.addAll(notices)
        val edited = message.toMutableMap()
        if (tools.isEmpty()) edited.remove(TOOL_CALLS) else edited[TOOL_CALLS] = JsonArray(tools)
        if (!keepLegacy) edited.remove(CHAT_FUNCTION_CALL)
        edited["content"] = append(message["content"], notices.joinToString("\n"))
        val updated = JsonObject(choice + ("message" to JsonObject(edited)))
        return calls.finish(updated, tools.isNotEmpty() || keepLegacy)
    }

    private fun append(content: JsonElement?, notice: String): JsonElement {
        if (content is JsonArray) {
            val text = JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(notice)))
            return JsonArray(content + text)
        }
        val previous = JsonScalars.strIfString(content)
        return JsonPrimitive(if (previous.isEmpty()) notice else "$previous\n$notice")
    }

    private fun permitted(tool: JsonElement, notices: MutableList<String>): Boolean {
        val names = (tool as? JsonObject)?.let(calls::names).orEmpty()
        val notice = calls.denial(names) ?: return true
        notices.add(notice)
        return false
    }
}
