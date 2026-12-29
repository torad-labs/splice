package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning

/** Requests that carry a document, in the user's message or in the result of the `call-document` tool call. The
 *  blocks go in as given, so a test can still change them after the request is built. */
internal object DocumentRequestFixture {
    val standard = ResponsesQuirks(providerTag = "openai", lite = ResponsesLiteQuirks())
    val options = BuildOptions(
        compact = false,
        models = ModelIds(original = "openai--gpt-4.1", upstream = "gpt-4.1"),
        reasoning = RequestedReasoning(effort = null, summary = null, display = ReasoningDisplay.OFF),
        handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
    )

    fun request(blocks: List<JsonObject>, toolResult: Boolean): JsonObject = buildJsonObject {
        put("model", "m")
        put(
            "messages",
            buildJsonArray {
                if (toolResult) {
                    add(message("assistant", listOf(readCall())))
                    add(message("user", listOf(readResult(blocks))))
                } else {
                    add(message("user", blocks))
                }
            },
        )
    }

    private fun message(role: String, content: List<JsonObject>): JsonObject = buildJsonObject {
        put("role", role)
        put("content", JsonArray(content))
    }

    private fun readCall(): JsonObject = buildJsonObject {
        put("type", "tool_use")
        put("id", "call-document")
        put("name", "Read")
        put("input", buildJsonObject {})
    }

    private fun readResult(blocks: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", "call-document")
        put("content", JsonArray(blocks))
    }

    fun document(source: JsonObject, title: String? = null, context: String? = null): JsonObject = buildJsonObject {
        put("type", "document")
        put("source", source)
        title?.let { put("title", it) }
        context?.let { put("context", it) }
    }

    fun source(type: String, field: String, value: JsonElement, mime: String? = null): JsonObject = buildJsonObject {
        put("type", type)
        put(field, value)
        mime?.let { put("media_type", it) }
    }

    fun blockText(value: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", value)
    }

    /** The input item a text block or a document's words become. */
    fun text(value: String): JsonObject = buildJsonObject {
        put("type", "input_text")
        put("text", value)
    }
}
