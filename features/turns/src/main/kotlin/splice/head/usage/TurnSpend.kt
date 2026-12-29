// Split out of splice/head/turn/TurnTelemetry.kt (2026-10-13, the concentration ratchet): where a
// turn's spend lands once its perf row exists. Both sinks are best-effort and were TurnTelemetry's
// only reason to know about the quota rollup and the budget; the bodies are unchanged.
package splice.head.usage

import splice.core.budget.HeadBudget
import splice.core.budget.NoHeadBudget
import splice.core.model.TurnPrice
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.head.perf.RetiredRows

/** The two places a served turn's spend is told: the hourly quota rollup and the head's daily budget. */
internal class TurnSpend(
    /** The hourly quota rollup, or null on a head assembled without one — then a turn records no
     *  economics, which is the honest reading, never a zero-burn row. */
    private val economics: EconomicsStore? = null,
    /** V4-133 review: the head's daily spend budget, told each turn's spend beside its perf row.
     *  Defaulted because tests build TurnTelemetry directly; the one production site (TurnDriver)
     *  passes the head's own, and HeadBudgetTest fails if a served turn stops reaching it. */
    private val budget: HeadBudget = NoHeadBudget,
    /** #523: once the head has retired, the day's spend is the next daemon's to count, from the row left for it. */
    private val retired: RetiredRows? = null,
    /** The card this route prices its turns at, in the books it shares with other routes: told to the hourly rollup and
     *  carried on the row's account for the session totals. Null prices at the books' own card. */
    val price: TurnPrice? = null,
) {
    /** V4-133 review: the day's spend moves by THIS row — its own ts, model and counters, the same
     *  facts a restarted daemon reads back from the file. Best-effort like [economics]: a
     *  budget that throws must never fail the turn it is weighing. A local refusal writes no spend,
     *  because it spent nothing. */
    fun spend(
        rowTs: Long,
        model: String,
        counters: Map<String, Long>,
        account: String?,
        outcome: String,
    ) {
        if (retired?.isRetired == true) return
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable { budget.spentOn(account, rowTs, model, counters, outcome) },
            "turn_spend.budget",
        )
    }

    /** Fold this turn into the hourly quota rollup. The perf snapshot [turn] is read from is the single source for
     *  BOTH the JSONL row and this store, so the dashboard can never disagree with the log line. For the same reason
     *  the turn goes into the hour of [rowTs], its row's time, at that hour's price: it is counted once its row is on
     *  disk, which can be after the hour, and one a retired head finished is counted only when a turn of the next
     *  daemon ends, which on a quiet head can be hours later.
     *  Wrapped because recordPerf's contract is never-throws and telemetry must not fail a turn. */
    fun economics(rowTs: Long, turn: TurnEconomics, account: String?, outcome: String) {
        val store = economics ?: return
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                if (price == null) {
                    store.record(turn, account, outcome, rowTs)
                } else {
                    store.record(turn, account, outcome, rowTs, price)
                }
            },
            "turn_spend.economics_rollup",
        )
    }
}
