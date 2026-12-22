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
import splice.codemode.bridge.CODE_MODE_FIELD_TYPE
import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.TYPE_CUSTOM_OUTPUT
import splice.core.util.JsonScalars

/** Puts each script the client ran back into the request as the call the model made and the output it was given. The
 *  pair is a function of the client's history and the saved output alone, so it is the same bytes on every request. */
internal class ClientScriptHistory(private val json: Json, private val outputs: ClientScriptOutputs) {
    private val calls = ClientScriptCalls()

    fun restore(request: JsonObject): JsonObject {
        val input = request[CODE_MODE_FIELD_INPUT] as? JsonArray ?: return request
        val kinds = HashMap<String, String>()
        var changed = false
        val restored = input.flatMap { element ->
            val pair = (element as? JsonObject)?.let { item(it, kinds) }
            if (pair != null) changed = true
            pair ?: listOf(element)
        }
        return if (changed) JsonObject(request + (CODE_MODE_FIELD_INPUT to JsonArray(restored))) else request
    }

    private fun item(item: JsonObject, kinds: MutableMap<String, String>): List<JsonElement>? {
        val callId = JsonScalars.str(item, CODE_MODE_FIELD_CALL_ID)?.let(calls::callId) ?: return null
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

private const val TYPE_FUNCTION_OUTPUT = "function_call_output"
private const val FIELD_OUTPUT = "output"
