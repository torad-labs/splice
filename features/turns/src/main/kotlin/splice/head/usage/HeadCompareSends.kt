// NEW: Oct 12, 2026 — a Compare models send is real spend on this head's account, so it leaves what a request leaves:
// a Requests row, an hourly-rollup entry and the day's spend, and it is weighed by the same budget a
// turn is. It is NOT a turn: no session, no trace, no client, so it takes the budget's admit() and writes its row
// here, not in the turn pipeline. The row carries PerfKeys.COMPARE, which keeps it out of "no project".
package splice.head.usage

import splice.core.budget.BudgetBlock
import splice.core.model.TurnBill
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.perf.PerfSnapshot
import splice.core.perf.PerfTurnIds
import splice.core.perf.TurnPerf
import splice.core.turn.Usage
import splice.core.turn.noRequestUsage
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.head.HeadDeps
import splice.head.perf.PerfAccount
import splice.head.perf.PerfRowMeta
import splice.head.perf.PerfTranscriptIds
import splice.storage.io.FileIoTask

/** What one Compare models send was and how it ended. [usage] is null where the stream said nothing about tokens.
 *  [request] is the id the send's row carries as its `turn_id` and its playground reply names, so the console opens the
 *  send's row on Activity (activity.html#request=<id>); a send has no trace, so the row carries no `turn`. */
public data class CompareAnswer(
    val model: String,
    val account: String?,
    val outcome: String,
    val elapsedMs: Long,
    val usage: Usage?,
    val request: String? = null,
)

/** The head's side of a Compare models send: the budget's answer before the send, and the record after it. */
public interface CompareSends {
    /** Null admits the send; a [BudgetBlock] refuses it, and the refusal has left its row before this returns. */
    public fun admit(model: String, account: String?): BudgetBlock?

    /** The send went out and ended as [answer] says: its row, its rollup entry and its spend. A refusal by [admit]
     *  never reaches here, and leaves its row alone. */
    public fun answered(answer: CompareAnswer)
}

internal class HeadCompareSends(private val deps: HeadDeps) : CompareSends {
    private val clock get() = deps.seams.clock

    override fun admit(model: String, account: String?): BudgetBlock? {
        val block = deps.quotaBundle.budget.admit() ?: return null
        val perf = TurnPerf(clock = clock)
        perf.mark(PerfKeys.TOTAL)
        perf.setCount(PerfKeys.ATTEMPTS, 0)
        perf.setCount(PerfKeys.COMPARE, 1)
        TurnBill.counters(noRequestUsage).forEach { (key, value) -> perf.setCount(key, value) }
        write(CompareAnswer(model, account, OutcomeTag.BUDGET_BLOCKED.wire, 0L, null), perf.snapshot(), spend = false)
        return block
    }

    override fun answered(answer: CompareAnswer) {
        val perf = TurnPerf(clock = clock)
        perf.mark(PerfKeys.TOTAL)
        perf.setCount(PerfKeys.ATTEMPTS, 1)
        perf.setCount(PerfKeys.COMPARE, 1)
        answer.usage?.let { TurnBill.counters(it).forEach { (key, value) -> perf.setCount(key, value) } }
        write(answer, perf.snapshot(), spend = true)
    }

    /** A refused send leaves its row only: no rollup entry and no spend, as a refused turn leaves none, so the live hour
     *  agrees with the hour EconomicsFromRows rebuilds from the rows, which skips a refusal. */
    private fun write(send: CompareAnswer, snap: PerfSnapshot, spend: Boolean) {
        val (model, account, outcome) = send
        // The row, the hour and the day's spend are all dated by this one moment.
        val ts = deps.stores.perfStats.clock()
        val _ = deps.stores.perfStats.record(
            PerfRowMeta(
                model,
                outcome,
                compact = false,
                session = null,
                account = PerfAccount(account),
                transcript = PerfTranscriptIds(turns = PerfTurnIds(trace = null, request = send.request)),
            ),
            snap,
            at = ts,
            whole = if (spend) FileIoTask { economics(ts, snap, send) } else FileIoTask { },
        )
        if (spend) {
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable {
                    deps.quotaBundle.budget.spentOn(account, ts, model, snap.counters, outcome)
                },
                "head_compare_sends.budget_spend",
            )
        }
    }

    private fun economics(ts: Long, snap: PerfSnapshot, send: CompareAnswer) {
        val store = deps.stores.economicsStore ?: return
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                store.record(SnapshotEconomics().of(snap, send.model), send.account, send.outcome, ts)
            },
            "head_compare_sends.economics_record",
        )
    }
}
