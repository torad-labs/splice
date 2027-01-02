// NEW: V4-133 review — a head's daily spend budget as the turn path sees it.
//
// The console promises "`warn` tells the operator, `block` refuses the turn"
// (console/src/entities/budget/model/types.ts), and until this port nothing on the turn path read a
// budget at all: GET/PUT /api/budgets stored and served the rows, and every turn ran regardless.
//
// WHY IN CORE. The two sides of the port live in modules that cannot see each other: the head that
// admits and records a turn is :features-turns, the budgets and the alert settings are
// :features-usage, and neither depends on the other. Both depend on core, so the contract sits here
// and :app hands each head its own ledger (HeadServerFactory, from ConsoleEventPublisher.budgets).
package splice.core.budget

import splice.core.perf.OutcomeTag
import java.time.Instant

/** A refused turn. The client's line says the budget's [limit], the operator's figure as splice spells it, and
 *  [resetsAt], when the budget's day ends (SpliceLines). [message] is the console's sentence for a Compare send it
 *  refuses, and [detail] is the log and perf-row detail. [amounts] is what the refusal measured, for a page that draws
 *  the spend against the limit; a refusal that measured nothing carries none. */
public data class BudgetBlock(
    val message: String,
    val detail: String,
    val limit: String,
    val resetsAt: Instant,
    val amounts: BudgetAmounts? = null,
)

/** The day's spend and the limit it met, in dollars: the two numbers [BudgetBlock.message] says in words. */
public data class BudgetAmounts(val spentUsd: Double, val limitUsd: Double)

/** One head's budget. EVERY METHOD RUNS ON THE TURN PATH and must never throw; an implementation
 *  that has to read history does it once per daemon lifetime, never per turn. */
public interface HeadBudget {
    /** Called once per turn before it is served. Null admits it; a [BudgetBlock] refuses it. A
     *  `warn` budget that has been reached tells the operator here and still admits the turn. */
    public fun admit(): BudgetBlock?

    /** A turn's perf row was written at [atMs] (wall clock) for [model] with [counters], the row's
     *  own token counters (splice.core.perf.PerfKeys). This is how the day's spend moves. */
    public fun spent(atMs: Long, model: String, counters: Map<String, Long>)

    /** [spent] for a turn that [account] carried. A ledger that keeps a plan's requests out of a key's budget reads the
     *  account here; any other budget takes the turn as [spent] does. */
    public fun spentOn(
        account: String?,
        atMs: Long,
        model: String,
        counters: Map<String, Long>,
        /** The row's outcome tag: a failed request with no usage is counted as failed, not as a request with no price. */
        outcome: String = OutcomeTag.OK.wire,
    ) {
        spent(atMs, model, counters)
    }

    /** Asked between two rounds of one turn (docs/specs/harness.md, decision 15): the turn has billed [counters] on
     *  [model] so far, carried by [account], and none of it is in the day's spend yet. Why the turn ends here, in words
     *  its person reads, when a budget that blocks is reached with it; null while the turn may go on. */
    public fun endsAfter(account: String?, model: String, counters: Map<String, Long>): String? = null
}

/** The head with no budget: a head built outside the daemon (tests, tools). Every production head
 *  gets a real one from HeadServerFactory, pinned by BudgetWiringPinTest. */
public object NoHeadBudget : HeadBudget {
    override fun admit(): BudgetBlock? = null

    override fun spent(atMs: Long, model: String, counters: Map<String, Long>): Unit = Unit
}
