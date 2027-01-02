// NEW: what a turn has spent, asked between its rounds (docs/specs/harness.md, decision 15). A turn whose model calls a
// tool splice answers is several requests to its provider, and a budget read only before the turn would let it spend
// without bound inside one. So before splice works the calls that lead to another round, the turn asks here whether it
// may go on, with what its rounds have billed so far: the listener that relayed it answers from the budgets and the
// token cap its person is held to (server-mode.md, F3 and F12), and the head's own daily budget answers for the head.
package splice.head.usage

import splice.core.budget.HeadBudget
import splice.core.model.TurnBill
import splice.core.server.SpentLimit
import splice.core.server.TurnLimit
import splice.core.turn.TurnMeta
import splice.core.turn.Usage

internal class RoundSpend(private val report: ServedTurnReport, private val budget: HeadBudget) {

    /** Why [meta]'s turn ends before its next round, having billed [soFar] on [account]; null while it may go on,
     *  and for a turn that has billed nothing yet. */
    fun ends(meta: TurnMeta, soFar: Usage?, account: String?): SpentLimit? {
        val row = soFar?.let(TurnBill::counters) ?: return null
        return report.endsAfter(meta, row) ?: budget.endsAfter(account, meta.route.upstreamModel, row)
            ?.let { SpentLimit(TurnLimit.PROVIDER_BUDGET, it) }
    }
}
