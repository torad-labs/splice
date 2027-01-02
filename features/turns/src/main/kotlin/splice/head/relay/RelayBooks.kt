// NEW: gateway Responses. A relayed request is real spend on the provider's login, so it leaves what a turn leaves: a
// Requests row, the hour's rollup entry and the day's spend. It is written here because no turn was driven: the row is
// dated when the request ended, names the model the client asked the upstream for and the login it ran on, and counts
// the tokens the stream's own last event reported.
package splice.head.relay

import splice.core.model.TurnBill
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.perf.PerfSnapshot
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.head.HeadDeps
import splice.head.perf.PerfAccount
import splice.head.perf.PerfRowMeta
import splice.head.usage.SnapshotEconomics
import splice.storage.io.FileIoTask

internal class RelayBooks(private val deps: HeadDeps) {
    /** [run]'s row. A request that was never sent (a refusal of splice's own) leaves its row alone, as a refused
     *  turn does, so the live hour agrees with the hour rebuilt from the rows. */
    fun record(run: RelayRun) {
        val perf = run.perf
        perf.mark(PerfKeys.TOTAL)
        val usage = run.ended?.usage
        usage?.let { TurnBill.counters(it).forEach { (key, value) -> perf.setCount(key, value) } }
        // A request ended with no answer to its client was cut: by the client's hang-up or by the daemon stopping.
        val outcome = run.outcome ?: if (run.clientLeft) OutcomeTag.CLIENT_ABORT.wire else OutcomeTag.CANCELLED.wire
        val account = run.account?.account?.label
        val snap = perf.snapshot()
        val sent = perf.count(PerfKeys.ATTEMPTS) > 0
        val at = deps.stores.perfStats.clock()
        val session = run.session?.take(SESSION_TAG_CHARS)
        val meta = PerfRowMeta(run.model, outcome, compact = false, session = session, account = PerfAccount(account))
        val _ = deps.stores.perfStats.record(
            meta,
            snap,
            at = at,
            whole = if (sent) FileIoTask { economics(at, snap, meta) } else FileIoTask { },
        )
        if (!sent) return
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                deps.quotaBundle.budget.spentOn(account, at, run.model, snap.counters, outcome)
            },
            "relay_books.budget_spend",
        )
    }

    private fun economics(at: Long, snap: PerfSnapshot, meta: PerfRowMeta) {
        val store = deps.stores.economicsStore ?: return
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                store.record(SnapshotEconomics().of(snap, meta.model.orEmpty()), meta.account.label, meta.outcome, at)
            },
            "relay_books.economics_record",
        )
    }
}
