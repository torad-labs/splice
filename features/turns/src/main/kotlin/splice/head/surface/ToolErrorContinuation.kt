package splice.head.surface

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.head.turn.TurnInputs
import splice.upstream.RoundBody

/** Only a round whose entire answer was withheld can be replayed as a tool exchange. For translated
 *  providers, append in Messages grammar and run the original builder, never splice Messages into vendor JSON. */
internal class ToolErrorContinuation(private val inputs: TurnInputs) {
    private val appended = mutableListOf<JsonObject>()

    /** The request the last correction built. Any other body but the turn's first carries history, such as a search
     *  result or a re-anchor, that a rebuild from the asked request would drop. */
    private var corrected: JsonObject? = null

    fun next(body: RoundBody, denied: Collection<DeniedTool>): RoundBody? {
        val sent = (body as? RoundBody.Tree)?.element as? JsonObject ?: return null
        val exchange = exchange(denied) ?: return null
        return append(sent, exchange)
    }

    private fun append(sent: JsonObject, exchange: List<JsonObject>): RoundBody? {
        val rebuild = inputs.rebuild ?: return extended(sent, exchange)?.let { RoundBody.Tree(it) }
        if (sent !== inputs.built.requestBody && sent !== corrected) return null
        val request = extended(rebuild.asked, appended + exchange) ?: return null
        appended += exchange
        return RoundBody.Tree(rebuild.built(request, inputs.built).requestBody.also { corrected = it })
    }

    /** [request] with [more] after its messages; null where it has none. */
    private fun extended(request: JsonObject, more: List<JsonObject>): JsonObject? {
        val history = request["messages"] as? JsonArray ?: return null
        return JsonObject(request + ("messages" to JsonArray(history + more)))
    }

    private fun exchange(denied: Collection<DeniedTool>): List<JsonObject>? {
        val calls = denied.map { tool ->
            val input = tool.arguments() ?: return null
            buildJsonObject {
                put("type", "tool_use")
                put("id", tool.id)
                put("name", tool.name)
                put("input", input)
            }
        }
        val results = denied.map { tool ->
            buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", tool.id)
                put("is_error", true)
                put("content", tool.detail)
            }
        }
        return listOf(message("assistant", calls), message("user", results))
    }

    private fun message(role: String, blocks: List<JsonObject>): JsonObject = buildJsonObject {
        put("role", role)
        put("content", JsonArray(blocks))
    }
}
