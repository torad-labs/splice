// NEW: any-harness. An OpenAI Chat Completions request read as the Messages request the gateway's turns are made of.
// A client that speaks Chat Completions (OpenCode, Pi, any OpenAI SDK) is answered by the same turn every caller of
// the gateway gets, so what Splice does around a turn is done for it too; this file is the half that faces the
// request, and ChatChunks and ChatCompletion are the half that faces the answer.
//
// What a Messages request has no place for is not dropped in silence where the answer would differ: more than one
// choice, a tool that is not a function, a part that is neither text nor an image and a `json_object` format are
// refused by name. Sampling hints no Messages request carries (`seed`, the penalties, `logit_bias`, `logprobs`) and
// the bookkeeping fields (`store`, `metadata`, `user`, `service_tier`) are left out: they change no turn of Splice's.
package splice.desktop.chat

import io.ktor.http.Headers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.INCLUDE_USAGE

/** A Chat Completions request as the gateway read it. */
internal sealed class ChatAsked {
    /** [body] is the Messages request it asks for; [model] is the name it asked by, which its answer says back;
     *  [usage] is whether a streamed answer ends on a usage chunk (`stream_options.include_usage`). */
    data class Turn(val body: JsonObject, val model: String, val usage: Boolean) : ChatAsked()

    /** A request no turn can be made of, and why, in words its sender reads. */
    data class Refused(val why: String) : ChatAsked()
}

internal class CompletionRequest {
    /** [request] as a Messages request, with the conversation [headers] or the request itself names as its session. */
    fun read(request: JsonObject, headers: Headers): ChatAsked {
        val refused = unsupported(request)
        if (refused != null) return ChatAsked.Refused(refused)
        val turns = when (val read = ChatMessages().read(request["messages"])) {
            is ChatTurns.Refused -> return ChatAsked.Refused(read.why)
            is ChatTurns.Read -> read
        }
        val tools = when (val read = tools(request["tools"])) {
            is ChatTools.Refused -> return ChatAsked.Refused(read.why)
            is ChatTools.Read -> read.tools
        }
        val model = JsonScalars.str(request, "model").orEmpty()
        val body = buildJsonObject {
            put("model", model)
            put("messages", turns.messages)
            if (turns.system.isNotEmpty()) put("system", turns.system)
            if (tools.isNotEmpty()) put("tools", tools)
            put("stream", streamed(request))
            options(request, session(request, headers)).forEach { (field, value) -> put(field, value) }
        }
        val usage = JsonScalars.str(request["stream_options"] as? JsonObject, INCLUDE_USAGE) == "true"
        return ChatAsked.Turn(body, model, usage)
    }

    /** What [request] asks of the turn beyond its conversation and tools, each under the field Messages names it by. */
    private fun options(request: JsonObject, session: String?): Map<String, JsonElement> {
        val carried = PASSED_FIELDS.associateWith { request[it] }
        val named = mapOf(
            "tool_choice" to toolChoice(request),
            "max_tokens" to (request["max_completion_tokens"] ?: request["max_tokens"]),
            "stop_sequences" to stops(request["stop"]),
            "output_config" to format(request),
            "metadata" to session?.let(::metadata),
        )
        return (carried + named).mapNotNull { (field, value) ->
            value?.takeUnless { it is JsonNull }?.let { field to it }
        }.toMap()
    }

    /** [session] as Messages carries a conversation's name: under `session_id`, in the JSON string `user_id` is. */
    private fun metadata(session: String): JsonObject {
        val ids = buildJsonObject { put("session_id", session) }
        return buildJsonObject { put("user_id", JsonWire.string(ids)) }
    }

    /** Whether [request] asks for its answer as a stream. */
    fun streamed(request: JsonObject): Boolean = JsonScalars.str(request, "stream") == "true"

    private fun unsupported(request: JsonObject): String? {
        val choices = JsonScalars.long(request, "n")
        val format = JsonScalars.str(request["response_format"] as? JsonObject, "type")
        return when {
            choices != null && choices != 1L -> "`n` is $choices: the gateway answers one choice a request"
            format == "json_object" ->
                "`response_format` of type `json_object` is not carried; `json_schema` with a schema is"
            else -> null
        }
    }

    private fun tools(given: JsonElement?): ChatTools {
        val listed = given as? JsonArray ?: return ChatTools.Read(JsonArray(emptyList()))
        val tools = listed.map { entry ->
            val tool = entry as? JsonObject
            val function = tool?.get(FUNCTION_TOOL) as? JsonObject
            val name = JsonScalars.str(function, "name")
            val kind = JsonScalars.str(tool, "type")
            if (kind != FUNCTION_TOOL || name == null) {
                val said = kind?.takeUnless { it == FUNCTION_TOOL } ?: "one with no name"
                return ChatTools.Refused("a tool of type `$said` is not carried: the gateway takes `function` tools")
            }
            buildJsonObject {
                put("name", name)
                JsonScalars.str(function, "description")?.let { put("description", it) }
                put("input_schema", function?.get("parameters") as? JsonObject ?: EMPTY_SCHEMA)
            }
        }
        return ChatTools.Read(JsonArray(tools))
    }

    /** `tool_choice` as Messages says it, with `parallel_tool_calls: false` on it where a choice can carry it. */
    private fun toolChoice(request: JsonObject): JsonObject? {
        val given = request["tool_choice"]
        val named = JsonScalars.str((given as? JsonObject)?.get(FUNCTION_TOOL) as? JsonObject, "name")
        val kind = if (named != null) "tool" else CHOICES[JsonScalars.str(given)]
        val serial = JsonScalars.str(request, "parallel_tool_calls") == "false"
        if (kind == null && !serial) return null
        return buildJsonObject {
            put("type", kind ?: "auto")
            if (named != null) put("name", named)
            if (serial && kind != "none") put("disable_parallel_tool_use", true)
        }
    }

    private fun stops(given: JsonElement?): JsonArray? = when (given) {
        is JsonArray -> given.takeIf { it.isNotEmpty() }
        is JsonPrimitive -> JsonScalars.str(given)?.let { JsonArray(listOf(JsonPrimitive(it))) }
        is JsonObject, null -> null
    }

    private fun format(request: JsonObject): JsonObject? {
        val asked = request["response_format"] as? JsonObject
        if (JsonScalars.str(asked, "type") != "json_schema") return null
        val schema = (asked?.get("json_schema") as? JsonObject)?.get("schema") as? JsonObject ?: return null
        return buildJsonObject {
            put(
                "format",
                buildJsonObject {
                    put("type", "json_schema")
                    put("schema", schema)
                },
            )
        }
    }

    /** The conversation a request belongs to, by the first name its client gave it: a harness's session header, or
     *  the key it asks its prompt be cached under. */
    private fun session(request: JsonObject, headers: Headers): String? =
        SESSION_HEADERS.firstNotNullOfOrNull { headers[it]?.takeIf(String::isNotBlank) }
            ?: JsonScalars.str(request, "prompt_cache_key")?.takeIf(String::isNotBlank)
}

/** The tools of a request, or why they cannot be carried. */
internal sealed class ChatTools {
    data class Read(val tools: JsonArray) : ChatTools()
    data class Refused(val why: String) : ChatTools()
}

// What a request asks for under the same name in both APIs.
private val PASSED_FIELDS = listOf("temperature", "top_p", "reasoning_effort")

// `tool_choice` said in one word, and the kind Messages calls it.
private val CHOICES = mapOf("auto" to "auto", "none" to "none", "required" to "any")

// The headers a harness names its conversation in: OpenCode's, Codex's and Pi's, and the one OpenRouter's clients send.
private val SESSION_HEADERS = listOf("x-session-id", "session-id", "session_id", "x-session-affinity")

// What a function that declares no parameters takes: Messages wants a schema on every tool.
private val EMPTY_SCHEMA = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {})
}

// The one kind of tool Chat Completions names that a turn carries, and the field its name and schema sit in.
private const val FUNCTION_TOOL = "function"
