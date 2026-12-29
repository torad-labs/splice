package splice.head

import splice.core.parse.AnthropicTurnBody
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.RoundInterceptor

/** [base], asked twice for each round, both on the sink the turn answers from, as code mode does when a script it ran
 *  leaves the client nothing to do. The turn ends on the second. */
internal class AsksTwice(private val base: Provider) : Provider by base {
    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(
            roundInterceptor = RoundInterceptor { bodyJson, _, postRound ->
                val _ = postRound(bodyJson)
                postRound(bodyJson)
            },
        )
}
