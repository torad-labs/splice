// A mixed command's budget caps what a KEY was charged. A request on a plan account is
// neither spent nor unpriced, today's or from before this daemon started.
package splice.usage.budgets

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.PerfKeys
import splice.usage.budgets.SyntheticBudget.BOOT
import splice.usage.budgets.SyntheticBudget.HEAD
import splice.usage.budgets.SyntheticBudget.MODEL
import splice.usage.budgets.SyntheticBudget.catalog
import splice.usage.perf.PerfRow
import splice.usage.perf.PerfTurnFacts
import java.nio.file.Path

class BudgetPlanSpendTest {
    // One million input tokens at $1 a million: exactly one dollar.
    private val oneDollar = mapOf(
        PerfKeys.IN_TOKENS to 1_000_000L,
        PerfKeys.CACHED_TOKENS to 0L,
        PerfKeys.CACHE_WRITE_TOKENS to 0L,
        PerfKeys.OUT_TOKENS to 0L,
    )
    private val onPlan = BudgetPlans { it == "plan" }

    private fun owner(tmp: Path, history: List<PerfRow> = emptyList()) =
        SyntheticBudget.owner(tmp, cap = 3.0, history)

    @Test
    fun `plan requests are not spent and a key request is, so a plan never trips the block`(@TempDir tmp: Path) {
        val owner = owner(tmp)
        val head = owner.forHead(HEAD, catalog, onPlan)
        repeat(5) { head.spentOn("plan", BOOT, MODEL, oneDollar) }
        assertNull(head.admit(), "five dollars of plan requests are no key spend")
        head.spentOn("key", BOOT, MODEL, oneDollar)
        assertNull(head.admit(), "one key dollar of three")
        head.spentOn("plan", BOOT, "synthetic-no-card", oneDollar)
        assertEquals(0L, owner.spending(HEAD)!!.unpricedTurns, "a plan request is no request without a price")
        head.spentOn("key", BOOT, MODEL, oneDollar + (PerfKeys.IN_TOKENS to 2_000_000L))
        assertNotNull(head.admit(), "two more key dollars make three and reach the limit")
    }

    @Test
    fun `plan requests from before the daemon started are left out of today's spend`(@TempDir tmp: Path) {
        fun row(ts: Long, account: String) =
            PerfRow(ts, "ok", oneDollar, facts = PerfTurnFacts(model = MODEL, account = account))
        val history = listOf(row(BOOT - 3, "plan"), row(BOOT - 2, "plan"), row(BOOT - 1, "key"))
        val owner = owner(tmp, history)
        val head = owner.forHead(HEAD, catalog, onPlan)
        assertNull(head.admit(), "two plan dollars and one key dollar are one dollar of 3")
        assertEquals(1.0, owner.spending(HEAD)!!.usedUsd!!, 1e-9)
    }
}
