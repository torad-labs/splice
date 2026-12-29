// NEW: the conversation the websocket session tests share.
package splice.dialect.responses.websocket

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning
import splice.dialect.responses.reasoning.RequestEncryptedReasoning
import splice.dialect.responses.request.BuildOptions
import splice.dialect.responses.request.ModelIds
import splice.dialect.responses.request.ReasoningHandoff
import splice.dialect.responses.request.RequestedReasoning
import splice.dialect.responses.request.ResponsesRequestBuilder
import splice.dialect.responses.request.responsesRequestJson

/** One growing tool conversation as the real request builder renders it, and what the server answered it with. */
internal object WsConversation {
    private val CODEX = ResponsesQuirks(providerTag = "claudex", lite = ResponsesLiteQuirks())
    const val KEY = "conv-1"
    const val GEN = 7L

    /** Independent server-emitted item: the rebuilt client echo must match every stable field. */
    private val SERVER_CALL_2: JsonObject = responsesRequestJson.parseToJsonElement(
        """{"type":"function_call","call_id":"call_2","name":"read","arguments":"{\"p\":\"2\"}"}""",
    ).jsonObject
    val CALL_2_EVIDENCE = WsServerEvidence(
        calls = mapOf("call_2" to SERVER_CALL_2),
        reasoning = mapOf("rs_env-call_2" to "env-call_2"),
    )

    private fun opts(effort: String? = null) = BuildOptions(
        compact = false,
        models = ModelIds(
            original = "claude-codex--gpt-5.6-sol",
            upstream = "gpt-5.6-sol",
        ),
        reasoning = RequestedReasoning(
            effort = effort,
            summary = null,
            display = ReasoningDisplay.TEXT,
        ),
        handoff = ReasoningHandoff(
            replay = InjectPriorReasoning(false),
            includeEncrypted = RequestEncryptedReasoning(true),
            decode = { data ->
                buildJsonObject {
                    put("type", JsonPrimitive("reasoning"))
                    put("id", JsonPrimitive("rs_$data"))
                    put("encrypted_content", JsonPrimitive(data))
                }
            },
            lookup = { id -> listOf("env-$id") },
        ),
    )

    fun build(json: String, effort: String? = null): JsonObject =
        AnthropicParse.parseAnthropicBody(json).let {
            ResponsesRequestBuilder(CODEX).build(it.typed, it.raw, opts(effort)).req
        }

    /** A conversation after [rounds] completed tool round-trips, optionally with a trailing text turn. */
    fun convo(rounds: Int, trailingUserText: String? = null, assistantText: String? = null): String {
        val msgs = mutableListOf("""{"role":"user","content":"start"}""")
        for (i in 1..rounds) {
            val text = if (i == rounds && assistantText != null) {
                """{"type":"text","text":"$assistantText"},"""
            } else {
                ""
            }
            msgs += """{"role":"assistant","content":[$text{"type":"tool_use","id":"call_$i","name":"read",""" +
                """"input":{"p":"$i"}}]}"""
            msgs += """{"role":"user","content":[{"type":"tool_result","tool_use_id":"call_$i",""" +
                """"content":"out$i"}]}"""
        }
        if (trailingUserText != null) msgs += """{"role":"user","content":"$trailingUserText"}"""
        return """{"model":"m","messages":[${msgs.joinToString(",")}]}"""
    }
}
