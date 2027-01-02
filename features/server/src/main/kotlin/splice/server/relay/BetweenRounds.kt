// NEW: server mode (docs/specs/server-mode.md, F3 and F12; docs/specs/harness.md, decision 15). What one served turn is
// asked between its rounds. A turn whose model calls a tool splice answers is several requests to its provider, and
// its person's budget and token cap were read only before the first. So before its head works the calls that lead to
// another round, it asks here with what the turn has billed so far, and is told why it ends when that, beside what the
// ledger already holds, has spent a budget that blocks or reached the tokens its person may use in a minute. Rounds
// are not turns: they count toward no turns a minute, and the turn keeps the place it holds.
package splice.server.relay

import splice.core.server.RoundGate
import splice.core.server.ServedSpend
import splice.core.server.SpentLimit
import splice.core.server.TurnLimit
import splice.server.profile.RoundTokens
import splice.server.profile.ServerParts

internal class BetweenRounds(private val parts: ServerParts, private val person: String) : RoundGate {
    // This turn's own share of its person's minute, counted whether or not a cap holds them now.
    private val rounds = RoundTokens()

    override fun ends(soFar: ServedSpend): SpentLimit? {
        val tokens = soFar.tokens.prompt + soFar.tokens.completion
        val overCap = parts.books.tokens.ends(person, parts.limits.tokenCap(person), rounds, tokens)
        return parts.books.budgets.ends(person, soFar.costUsd ?: 0.0)
            ?: overCap?.let { SpentLimit(TurnLimit.TOKENS_PER_MINUTE, it) }
    }
}
