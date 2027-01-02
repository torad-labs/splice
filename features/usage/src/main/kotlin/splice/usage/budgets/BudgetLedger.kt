// NEW: V4-133 review — ONE head's budget ledger: admit() before a turn, spent() after its perf row.
//
// THE LEDGER IS IN MEMORY, because the perf files it would otherwise re-read are up to 64 MiB a
// generation and admission runs on every turn. What memory cannot know is the spend a PREVIOUS daemon
// recorded earlier today, so a budgeted head reads its perf history ONCE: the rows from the local day
// start up to this daemon's boot. Every row at or after boot was written by this daemon and reached
// the ledger through spent(), so the cut at boot counts each turn exactly once. An unbudgeted head
// never reads anything, and a day that began after boot was seen whole, so it reads nothing either.
//
// ONE LOCK per ledger guards its day and claims one seed. History reads run on owned background I/O,
// never the admission thread. Until that seed lands, the live tally is explicitly partial.
package splice.usage.budgets

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import splice.core.budget.BudgetBlock
import splice.core.budget.HeadBudget
import splice.core.config.KnobWords
import splice.core.model.TurnBill
import splice.core.model.TurnPrice
import splice.core.perf.OutcomeTags
import splice.core.perf.PerfKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.usage.perf.PerfRowsSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What every head's ledger shares, built once by [BudgetEnforcement]. */
internal data class LedgerContext(
    val policy: BudgetPolicy,
    val alert: BudgetAlert,
    val log: LogSink,
    val clock: WallClock,
    /** Where a budget day begins and ends: the operator's own midnight, never UTC's. */
    val zone: ZoneId,
    /** Every perf row at or after this instant was written by this daemon. */
    val bootMs: Long,
    val seed: BudgetSeedRuntime,
) {
    /** The day [atMs] falls on in [zone], as an epoch day. */
    fun localDay(atMs: Long): Long = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate().toEpochDay()

    /** The instant [day] begins in [zone]. */
    fun dayStart(day: Long): Long = LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()
}

internal class BudgetLedger(
    private val head: String,
    private val price: TurnPrice,
    private val rows: PerfRowsSource,
    private val context: LedgerContext,
    private val plans: BudgetPlans,
) : HeadBudget {
    private val lock = Any()
    private var today = DayTally(context.localDay(context.clock()))

    override fun admit(): BudgetBlock? {
        val limit = limit() ?: return null
        val now = context.clock()
        val reached = seededFigures(now)?.takeIf { it.usd >= limit.usd } ?: return null
        if (limit.action == KnobWords.BUDGET_WARN) warnOnce(now, limit.usd)
        return reached.takeIf { limit.action == KnobWords.BUDGET_BLOCK }
            ?.let { BudgetText.refusal(head, it, limit.usd, Instant.ofEpochMilli(context.dayStart(it.day + 1))) }
    }

    override fun spent(atMs: Long, model: String, counters: Map<String, Long>) = spentOn(null, atMs, model, counters)

    override fun spentOn(account: String?, atMs: Long, model: String, counters: Map<String, Long>, outcome: String) {
        if (plans(account)) return // a plan covered it: not a key's spend, and not a request without a price
        val usd = price.lowerBoundUsd(model, counters, atMs)
        synchronized(lock) { tallyAt(atMs)?.let { charge(it, usd, counters, outcome) } }
        val limit = limit() ?: return
        val noPrice = usd == null && counters[PerfKeys.LOCAL_STEP] != 1L
        if (noPrice && !OutcomeTags.isFailedWithoutUsage(outcome, counters)) noteUnpriced(atMs, model)
        if (limit.action == KnobWords.BUDGET_WARN && reached(atMs, limit.usd)) warnOnce(atMs, limit.usd)
    }

    // why: between rounds the turn has no row yet, so what it billed so far is weighed beside the day, never charged
    // to it: the row charges it once, when the turn ends.
    override fun endsAfter(account: String?, model: String, counters: Map<String, Long>): String? {
        val limit = limit()?.takeIf { it.action == KnobWords.BUDGET_BLOCK } ?: return null
        val now = context.clock()
        val turn = if (plans(account)) 0.0 else price.lowerBoundUsd(model, counters, now) ?: 0.0
        val day = seededFigures(now) ?: return null
        return (day.usd + turn).takeIf { it >= limit.usd }?.let { BudgetText.ended(head, it, limit.usd) }
    }

    /** Read the exact enforcement ledger, never a second history total or a per-account attribution. */
    fun snapshot(): BudgetSpend {
        val now = context.clock()
        seededFigures(now)
        return synchronized(lock) {
            val tally = tallyAt(now) ?: return@synchronized BudgetSpend(null, 0)
            val complete = tally.seeded && tally.historyReadable && tally.unpriced == 0L
            val used = tally.usd.takeIf { complete }
            BudgetSpend(used, tally.unpriced, failedTurns = tally.failed)
        }
    }

    /** This head's budget, read live from the store the route writes, or null when it has none. */
    private fun limit(): Limit? {
        val row = context.policy.forHead(head) ?: return null
        return row.dailyUsd?.let { Limit(it, row.action) }
    }

    /** Names [model] in the head's log the first time today it could not be priced. */
    private fun noteUnpriced(atMs: Long, model: String) {
        if (synchronized(lock) { tallyAt(atMs)?.firstUnpriced(model) == true }) {
            context.log(
                "[${LogSafe.str(head)}][budget] model ${LogSafe.str(model)} has no complete price or token usage: " +
                    "its turns are not counted against the daily budget\n",
            )
        }
    }

    private fun reached(atMs: Long, limit: Double): Boolean = (seededFigures(atMs)?.usd ?: 0.0) >= limit

    /** Today's tally for [atMs], rolled forward on a new local day, or null for a row stamped on a day
     *  already gone (a turn that ended across midnight belongs to the day it was stamped). Called
     *  under [lock] only. */
    private fun tallyAt(atMs: Long): DayTally? {
        val day = context.localDay(atMs)
        if (day > today.day) today = DayTally(day)
        return today.takeIf { it.day == day }
    }

    /** Return the day's figures as they stand and claim at most one background seed for the day. */
    private fun seededFigures(atMs: Long): DayFigures? {
        val unseeded = synchronized(lock) {
            val tally = tallyAt(atMs) ?: return@synchronized null
            val dayStart = context.dayStart(tally.day)
            if (!tally.seeded && context.bootMs <= dayStart) tally.seed(DayTally(tally.day))
            tally.takeIf { !it.seeded && !it.seeding }?.also { it.seeding = true }
        }
        if (unseeded != null) {
            context.log("[${LogSafe.str(head)}][budget] today's spend is partial while pre-boot history loads\n")
            context.seed.scope.launch(context.seed.dispatcher) {
                val before = beforeBoot(unseeded.day)
                currentCoroutineContext().ensureActive()
                synchronized(lock) { unseeded.seed(before) }
                val limit = limit()
                if (limit?.action == KnobWords.BUDGET_WARN && reached(atMs, limit.usd)) warnOnce(atMs, limit.usd)
            }
        }
        return synchronized(lock) { tallyAt(atMs)?.figures() }
    }

    /** The spend recorded on [day] before this daemon's boot. */
    private fun beforeBoot(day: Long): DayTally {
        val before = DayTally(day)
        val dayStart = context.dayStart(day)
        val window = Cancellables.runCatchingCancellable { rows.window(dayStart) }
            .onFailure {
                before.historyReadable = false
                unread(it.toString())
            }
            .getOrNull() ?: return before
        window.readError?.let {
            before.historyReadable = false
            unread(it)
        }
        if (window.skipped > 0) {
            before.historyReadable = false
            unread("${window.skipped} historical request records could not be read")
        }
        window.rows.filter { it.ts in dayStart until context.bootMs && !plans(it.facts.account) }
            .forEach { charge(before, price.lowerBoundUsd(it.facts.model, it.fields, it.ts), it.fields, it.outcome) }
        return before
    }

    /** Dollars are charged for every row: [usd] is its lower bound, so reported spend counts even when a failed stream's
     *  whole price is unknown. A request with no price is COUNTED only when the Requests page lists it, and
     *  that page leaves out the steps splice answered itself, so a local step with no price is no request to count. */
    // why: a row that reported no usage is classified as the hourly economics classifies it, failed or without a price.
    // Its lower bound on a priced model is $0.00, not null, and charging that booked every 429 as $0 of inexact spend:
    // never counted failed, and the day never complete.
    private fun charge(tally: DayTally, usd: Double?, fields: Map<String, Long>, outcome: String) {
        val reported = TurnBill.fullyReported(fields)
        when {
            usd == null && fields[PerfKeys.LOCAL_STEP] == 1L -> Unit
            reported && usd != null -> tally.add(usd)
            OutcomeTags.isFailedWithoutUsage(outcome, fields) -> tally.add(null, failedNoUsage = true)
            reported || TurnBill.isEmpty(fields) -> tally.add(null)
            else -> tally.addLowerBound(usd)
        }
    }

    /** Today's earlier spend is short by what could not be read, and the head's log says so. */
    private fun unread(why: String) {
        context.log(
            "[${LogSafe.str(head)}][budget] today's spend before this daemon started is short: " +
                "${LogSafe.str(why)}\n",
        )
    }

    /** Tells the operator the budget is reached, once per local day per limit: a raised or lowered limit
     *  that is reached again is a new fact, a second turn over the same one is not. */
    private fun warnOnce(atMs: Long, limit: Double) {
        val spentToday = synchronized(lock) {
            val tally = tallyAt(atMs) ?: return
            if (!tally.firstWarning(limit)) return
            tally.usd
        }
        val amounts = BudgetText.amounts(spentToday, limit)
        context.log("[${LogSafe.str(head)}][budget] WARN reached: ${LogSafe.str(amounts)}\n")
        HandledFailures.recordResult(
            Cancellables.runCatchingCancellable {
                context.alert.budgetReached(head, BudgetText.warning(head, spentToday, limit))
            },
            "budget_ledger.warn_alert",
            context.log,
        )
    }
}
