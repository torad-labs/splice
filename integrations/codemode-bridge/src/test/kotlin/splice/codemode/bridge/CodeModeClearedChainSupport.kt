package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.turn.TurnOutcome
import splice.core.util.JsonScalars
import splice.upstream.BuiltTurn
import splice.upstream.RoundResult

/** What the suites that clear a chain of accepted callbacks share once each has built its own request. */
abstract class CodeModeClearedChainSupport : CodeModeBridgeTestSupport() {
    /** Posts [request], which GPT answers with [outcome]: what the client was sent, and the input GPT was. */
    protected suspend fun post(request: BuiltTurn, outcome: TurnOutcome): Pair<RecordingSink, List<JsonObject>> {
        val sink = RecordingSink()
        var sent = emptyList<JsonObject>()
        checkNotNull(request.roundInterceptor).intercept(request.requestBody.toString(), sink) { posted ->
            sent = Json.parseToJsonElement(posted).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
            RoundResult.Outcome(outcome)
        }
        return sink to sent
    }

    /** The call ids of the scripts [input] holds as GPT's own exec calls, in order. */
    protected fun scriptIds(input: List<JsonObject>): List<String?> =
        input.filter { JsonScalars.str(it, "type") == "custom_tool_call" }.map { JsonScalars.str(it, "call_id") }

    protected fun message(text: String): JsonObject = buildJsonObject {
        put("role", "user")
        put("content", text)
    }
}
