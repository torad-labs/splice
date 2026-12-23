package splice.codemode.bridge.clientscripts

import splice.codemode.bridge.CodexCodeModeWire
import splice.core.turn.TurnOutcome
import splice.core.util.JsonWire
import splice.upstream.InterceptedRoundPost
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundBodyPost
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink

/** Hands each script of a round to the client as one ordinary tool call, and ends the turn there. */
internal class ClientScriptInterceptor(
    private val context: ClientScriptContext,
    private val scripts: ClientScripts,
    private val wire: CodexCodeModeWire,
) : RoundInterceptor, RoundBodyInterceptor {
    private val calls = ClientScriptCalls()

    override suspend fun intercept(bodyJson: String, sink: WireSink, postRound: InterceptedRoundPost): RoundResult =
        intercept(RoundBody.Text(bodyJson), sink, postRound)

    override suspend fun intercept(body: RoundBody, sink: WireSink, postRound: InterceptedRoundPost): RoundResult {
        val sent = wire.upstream(wire.body(body))
        val result = if (postRound is RoundBodyPost) postRound.post(sent) else postRound(sent.text)
        if (result !is RoundResult.Outcome) return result
        val round = scripts.reported(context.turn, result.outcome)
        if (round !is TurnOutcome.Success || round.handoffs.customCalls.isEmpty()) return RoundResult.Outcome(round)
        for (call in round.handoffs.customCalls) {
            val index = sink.openTool(calls.blockId(call.callId), CLIENT_SCRIPT_TOOL)
            sink.inputJsonDelta(index, JsonWire.string(calls.input(scripts.register(context, call), call)))
            sink.closeBlock(index)
        }
        return RoundResult.Outcome(
            round.copy(hasToolUse = true, handoffs = round.handoffs.copy(customCalls = emptyList())),
        )
    }
}
