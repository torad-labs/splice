package splice.codemode.bridge.clientscripts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CODE_MODE_FIELD_CALL_ID
import splice.codemode.bridge.CODE_MODE_FIELD_INPUT
import splice.codemode.bridge.CODE_MODE_FIELD_ROLE
import splice.codemode.bridge.CODE_MODE_FIELD_TYPE
import splice.codemode.bridge.CODE_MODE_ROLE_USER
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.FIELD_OUTPUT
import splice.codemode.bridge.TYPE_ADDITIONAL_TOOLS
import splice.codemode.bridge.TYPE_CUSTOM_OUTPUT
import splice.codemode.bridge.history.TYPE_FUNCTION_OUTPUT
import splice.core.client.ClientNotes
import splice.core.util.JsonScalars
import splice.dialect.responses.request.ResponsesContextMessage
import splice.upstream.codemode.NativeCodeModeHistory

/** Puts each script the client ran back into the request as the call the model made and the output it was given. The
 *  pair is a function of the client's history and the saved output alone, so it is the same bytes on every request.
 *  A search the client ran for a script (ClientScriptLoader) is no call of the model's. What it loaded goes in as a
 *  context message, which pairs with nothing: a compaction may keep the search and drop the script. It is saved as it
 *  was first given, since a tool's server can change the tool or go away later. */
internal class ClientScriptHistory(private val json: Json, private val outputs: ClientScriptOutputs) {
    private val calls = ClientScriptCalls()
    private val notes = ClientNotes()
    private val history = NativeCodeModeHistory()

    /** [loads] is what each such search answered, by its id. */
    fun restore(request: JsonObject, loads: Map<String, String>): JsonObject {
        val input = request[CODE_MODE_FIELD_INPUT] as? JsonArray ?: return request
        val kinds = HashMap<String, String>()
        var changed = false
        val restored = withoutBoundaries(input, loads).flatMap { element ->
            val pair = (element as? JsonObject)?.let { load(it, loads) ?: item(it, kinds) }
            if (pair != null) changed = true
            pair ?: listOf(element)
        }
        return if (changed) JsonObject(request + (CODE_MODE_FIELD_INPUT to JsonArray(restored))) else request
    }

    /** [input] without the line the client writes after a search of its own, which nobody said. */
    private fun withoutBoundaries(input: List<JsonElement>, loads: Map<String, String>): List<JsonElement> =
        input.filterIndexed { at, item -> !isBoundary(item) || previousCall(input, at) !in loads }

    /** A direct tool's declaration can stand between the search result and Claude Code's boundary note. */
    private fun previousCall(input: List<JsonElement>, at: Int): String? {
        val prior = input.subList(0, at).asReversed().firstOrNull {
            JsonScalars.str(it as? JsonObject, CODE_MODE_FIELD_TYPE) != TYPE_ADDITIONAL_TOOLS
        }
        return callId(prior)
    }

    private fun isBoundary(item: JsonElement): Boolean {
        val message = item as? JsonObject
        return JsonScalars.str(message, CODE_MODE_FIELD_ROLE) == CODE_MODE_ROLE_USER &&
            JsonScalars.str(message, "content")?.let(notes::isBoundary) == true
    }

    private fun load(item: JsonObject, loads: Map<String, String>): List<JsonElement>? {
        val id = callId(item)?.takeIf(loads::containsKey) ?: return null
        if (JsonScalars.str(item, CODE_MODE_FIELD_TYPE) != TYPE_FUNCTION_OUTPUT) return emptyList()
        return listOf(outputs.find(id)?.output ?: told(id, loads.getValue(id)))
    }

    private fun told(id: String, answer: String): JsonElement =
        ResponsesContextMessage.item(LOADED + history.text(answer)).also { outputs.save(id, ClientScriptOutput(it)) }

    private fun callId(item: JsonElement?): String? = JsonScalars.str(item as? JsonObject, CODE_MODE_FIELD_CALL_ID)

    private fun item(item: JsonObject, kinds: MutableMap<String, String>): List<JsonElement>? {
        val callId = callId(item)?.let(calls::callId) ?: return null
        return when (JsonScalars.str(item, CODE_MODE_FIELD_TYPE)) {
            "function_call" -> {
                val input = JsonScalars.objectOrNull(json, JsonScalars.strOrEmpty(item["arguments"]))
                input?.let { calls.upstream(callId, it) }?.let { call ->
                    kinds[callId] = JsonScalars.strOrEmpty(call[CODE_MODE_FIELD_TYPE])
                    listOf(call)
                }
            }
            TYPE_FUNCTION_OUTPUT -> kinds[callId]?.let { kind -> answers(callId, kind, item) }
            else -> null
        }
    }

    private fun answers(callId: String, kind: String, item: JsonObject): List<JsonElement> {
        val saved = outputs.find(callId)
        val notifiedBy = saved?.notifiedBy.orEmpty().ifEmpty { callId }
        val notifications = saved?.notifications.orEmpty().map { text ->
            buildJsonObject {
                put(CODE_MODE_FIELD_TYPE, TYPE_CUSTOM_OUTPUT)
                put(CODE_MODE_FIELD_CALL_ID, notifiedBy)
                put("name", CODE_MODE_TOOL_NAME)
                put(FIELD_OUTPUT, text)
            }
        }
        val answer = buildJsonObject {
            put(CODE_MODE_FIELD_TYPE, if (kind == "custom_tool_call") TYPE_CUSTOM_OUTPUT else TYPE_FUNCTION_OUTPUT)
            put(CODE_MODE_FIELD_CALL_ID, callId)
            put(FIELD_OUTPUT, saved?.output ?: item[FIELD_OUTPUT] ?: JsonPrimitive(""))
        }
        return listOf(answer) + notifications + saved?.media.orEmpty()
    }
}

private const val LOADED = "The tools the last script found:\n"
