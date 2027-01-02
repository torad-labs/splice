// NEW: V4-133 review — every sentence a budget says: the refusal a client reads, the alert an operator
// reads, and the amounts the log and the perf row carry. USD is two decimals in Locale.ROOT, never the
// locale's separator, so the same spend reads the same in all three.
//
// V4-240: the day's spend is priced from rate cards, so it is an estimate of API cost and says so
// (ApiCostText); the budget beside it is the operator's own number and stays plain.
package splice.usage.budgets

import splice.core.budget.BudgetAmounts
import splice.core.budget.BudgetBlock
import splice.usage.ApiCostText
import java.time.Instant

internal object BudgetText {
    /** The block refusal: the head, the day's spend, the limit, when it lifts, how to lift it now, and
     *  how many of today's turns it could not count. */
    fun refusal(head: String, tally: DayFigures, limit: Double, resetsAt: Instant): BudgetBlock {
        val uncounted = uncounted(tally.unpriced)
        val partial = when {
            !tally.seeded -> " Earlier spend is still loading, so this tally is partial."
            tally.inexactRows > 0L -> " Some spend is not reported, so this tally is only a lower bound."
            !tally.historyReadable -> " Earlier spend could not all be read, so this tally is partial."
            else -> ""
        }
        return BudgetBlock(
            message = "splice refused this turn: head '$head' has run up ${ApiCostText.sentence(tally.usd)} " +
                "today against its ${ApiCostText.limit(limit)} daily budget, and the budget's action is " +
                "block. New turns on this head are refused until midnight, local time; to continue sooner, " +
                "raise or remove its limit in budgets.json in the splice state directory (an edit takes effect " +
                "without a restart)." +
                "$uncounted$partial",
            detail = "${amounts(tally.usd, limit)} unpriced_turns=${tally.unpriced}" +
                if (partial.isEmpty()) "" else " spend_complete=false",
            limit = ApiCostText.limit(limit),
            resetsAt = resetsAt,
            amounts = BudgetAmounts(spentUsd = tally.usd, limitUsd = limit),
        )
    }

    /** Why a turn ends between two of its rounds: the day's spend with what the turn has billed so far, the limit it
     *  reached, and how to go on (docs/specs/harness.md, decision 15). */
    fun ended(head: String, spent: Double, limit: Double): String =
        "head '$head' has run up ${ApiCostText.sentence(spent)} today with this turn, against its " +
            "${ApiCostText.limit(limit)} daily budget, and the budget's action is block. To go on before midnight, " +
            "local time, raise or remove its limit in budgets.json in the splice state directory, and ask the model " +
            "to continue"

    /** The model may have no rate card, or the provider may not have said what the turn used: the count keeps no reason. */
    private fun uncounted(turns: Long): String = when (turns) {
        0L -> ""
        1L -> " 1 turn today could not be priced and is not counted."
        else -> " $turns turns today could not be priced and are not counted."
    }

    /** The warn alert: the budget is reached and the head's turns continue. */
    fun warning(head: String, spent: Double, limit: Double): String =
        "splice: head '$head' reached its ${ApiCostText.limit(limit)} daily budget with " +
            "${ApiCostText.sentence(spent)} today. Its action is warn, so its turns continue."

    /** The machine-readable pair the log line and the perf-row detail carry: keys, not a figure a
     *  person reads as a charge, so no basis rides beside them. */
    fun amounts(spent: Double, limit: Double): String =
        "spent_usd=${ApiCostText.amount(spent)} limit_usd=${ApiCostText.amount(limit)}"
}
