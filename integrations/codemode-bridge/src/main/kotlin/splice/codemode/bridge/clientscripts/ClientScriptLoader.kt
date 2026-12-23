// Claude Code holds back the schemas of most tools and sends one only after its own ToolSearch has answered in the
// conversation. A script's search answers outside it, so its schemas would never come. Before the model reads the
// answer of a script that found such tools, Splice therefore has the client search for them once more as an ordinary
// call. The conversation keeps the shape every model accepts: a script's text and a search's references never share a
// result, which Claude's API refuses.
package splice.codemode.bridge.clientscripts

import splice.codemode.bridge.CLIENT_SEARCH_TOOL
import splice.codemode.bridge.ClientSearch
import splice.core.turn.TurnOutcome
import splice.core.util.JsonWire
import splice.upstream.InterceptedRoundPost
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink

/** Answers a turn with the client's search for the [tools] that [script] found, as [step]. Nothing goes upstream until
 *  the client comes back with it. */
internal class ClientScriptLoader(
    private val script: String,
    private val tools: Set<String>,
    private val step: TurnOutcome,
) : RoundInterceptor {
    override suspend fun intercept(bodyJson: String, sink: WireSink, postRound: InterceptedRoundPost): RoundResult {
        val index = sink.openTool(ClientScriptCalls().loadId(script), CLIENT_SEARCH_TOOL)
        sink.inputJsonDelta(index, JsonWire.string(ClientSearch().named(tools)))
        sink.closeBlock(index)
        return RoundResult.Outcome(step)
    }
}
