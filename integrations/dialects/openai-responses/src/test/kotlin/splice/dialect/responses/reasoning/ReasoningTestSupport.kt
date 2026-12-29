package splice.dialect.responses.reasoning

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.index.WireBlockIndex
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicParse
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesProvider
import splice.dialect.responses.ResponsesQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.TurnSignals
import splice.upstream.sse.WireSink
import kotlin.time.Duration.Companion.seconds

internal object ProbeAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok", "acct")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "stub")
}

internal object FixtureAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("fixture-token", "fixture-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fixture")
}

/** Minimal concrete provider with no state on disk, whose requests are built from [reasoning] as the operator has it. */
internal class ReasoningProbeProvider(reasoning: ReasoningSettings, log: LogSink = LogSink {}) : ResponsesProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "probe", label = "probe"),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-codex",
            models = listOf(ModelEntry(id = "gpt-5.6-sol", label = "sol", contextWindow = 400_000)),
            defaultContextWindow = 400_000,
        ),
        pinnedModel = "gpt-5.6-sol",
        auth = ProbeAuth,
        locations = ProviderLocations(baseUrl = "https://chatgpt.com/backend-api/codex"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    ),
    reasoning = reasoning,
    quirks = ResponsesQuirks(providerTag = "claudex", lite = ResponsesLiteQuirks()),
    log = log,
) {
    override fun extraHeaders(creds: Credentials): Map<String, String> = emptyMap()
}

/** Numbers the blocks it opens and keeps nothing: a client whose bytes a test does not read. */
internal class NullSink : WireSink {
    private var next = 0
    override suspend fun openText(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openThinking(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openTool(id: String, name: String): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) = Unit
    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
    override suspend fun closeBlock(index: WireBlockIndex) = Unit
    override suspend fun closeAll() = Unit
    override suspend fun addTextBlock(text: String) = Unit
    override suspend fun addRedactedThinking(data: String) = Unit
}

/** One claudex conversation whose opening leads to rounds of the `run` tool: what the client sends and what the
 *  upstream streams back. */
internal object RunToolHistory {
    const val OPENING: String = "fix the failing build"
    const val TOOLS: String =
        """"tools":[{"name":"run","description":"run","input_schema":{"type":"object","properties":{}}}]"""

    val opening = AnthropicParse.parseAnthropicBody(
        """{"model":"gpt-5.6-sol","max_tokens":1000,"messages":[{"role":"user","content":"$OPENING"}],$TOOLS}""",
    )

    val signals = TurnSignals(watchdogFired = { null }, clientGone = { false })

    fun ev(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    /** The upstream stream of one tool round: its reasoning item, then the call it planned. */
    fun toolRound(callId: String, cipher: String = "cipher-$callId") = listOf(
        ev("""{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning"}}"""),
        ev(
            """{"type":"response.output_item.done","output_index":0,""" +
                """"item":{"type":"reasoning","id":"rs_$callId","encrypted_content":"$cipher","summary":[]}}""",
        ),
        ev(
            """{"type":"response.output_item.added","output_index":1,""" +
                """"item":{"type":"function_call","call_id":"$callId","name":"run"}}""",
        ),
        ev("""{"type":"response.function_call_arguments.done","output_index":1,"arguments":"{}"}"""),
        ev(
            """{"type":"response.completed",""" +
                """"response":{"id":"r_$callId","usage":{"input_tokens":100,"output_tokens":7}}}""",
        ),
    )

    /** The client's request after the round's tool ran: the opening, the call, its result. */
    fun afterCall(callId: String) = AnthropicParse.parseAnthropicBody(
        """{"model":"gpt-5.6-sol","max_tokens":1000,"messages":[
            {"role":"user","content":"$OPENING"},
            {"role":"assistant","content":[{"type":"tool_use","id":"$callId","name":"run","input":{}}]},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"$callId","content":"ok"}]}
        ],$TOOLS}""",
    )

    /** The ciphertext of the reasoning item [input] carries right before [callId]'s function_call, or null when that
     *  call goes out with no reasoning in front of it. */
    fun reasoningBefore(input: List<JsonObject>, callId: String): String? {
        val at = input.indexOfFirst {
            it["type"]?.jsonPrimitive?.content == "function_call" && it["call_id"]?.jsonPrimitive?.content == callId
        }
        check(at >= 0) { "the request carries no function_call $callId: $input" }
        val before = input.getOrNull(at - 1)?.takeIf { it["type"]?.jsonPrimitive?.content == "reasoning" }
        return before?.get("encrypted_content")?.jsonPrimitive?.content
    }
}
