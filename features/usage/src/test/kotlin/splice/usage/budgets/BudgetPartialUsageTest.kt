package splice.usage.budgets

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnBill
import splice.core.perf.PerfKeys
import splice.core.turn.noRequestUsage
import splice.usage.budgets.SyntheticBudget.BOOT
import splice.usage.budgets.SyntheticBudget.HEAD
import splice.usage.budgets.SyntheticBudget.MODEL
import splice.usage.budgets.SyntheticBudget.catalog
import splice.usage.perf.PerfRow
import splice.usage.perf.PerfTurnFacts
import java.nio.file.Path

class BudgetPartialUsageTest {
    private val inputOnly = mapOf(
        PerfKeys.IN_TOKENS to 1_000_000L,
        PerfKeys.CACHED_TOKENS to 0L,
        PerfKeys.CACHE_WRITE_TOKENS to 0L,
    )

    private fun owner(tmp: Path, history: List<PerfRow> = emptyList()) =
        SyntheticBudget.owner(tmp, cap = 0.5, history)

    @Test
    fun `a no-request refusal leaves current budget spend complete and exactly zero`(@TempDir tmp: Path) {
        val owner = owner(tmp)
        val head = owner.forHead(HEAD, catalog)
        head.spent(BOOT, MODEL, TurnBill.counters(noRequestUsage))
        assertNull(head.admit())
        val spend = owner.spending(HEAD)!!
        assertNotNull(spend.usedUsd)
        assertEquals(0.0, spend.usedUsd)
    }

    @Test
    fun `historical no-card no-request refusals keep budget spend exact`(@TempDir tmp: Path) {
        val row = PerfRow(
            BOOT - 1,
            "error:local-refusal",
            TurnBill.counters(noRequestUsage),
            facts = PerfTurnFacts(model = "synthetic-no-card"),
        )
        val owner = owner(tmp, listOf(row))
        assertNull(owner.forHead(HEAD, catalog).admit())
        val spend = owner.spending(HEAD)!!
        assertNotNull(spend.usedUsd)
        assertEquals(0.0, spend.usedUsd)
    }

    @Test
    fun `a torn stream still charges reported input while its complete spend stays unknown`(@TempDir tmp: Path) {
        val owner = owner(tmp)
        val head = owner.forHead(HEAD, catalog)
        head.spent(BOOT, MODEL, inputOnly)
        assertNotNull(head.admit(), "the reported input alone exceeds the spend limit")
        val spend = owner.spending(HEAD)!!
        assertNull(spend.usedUsd, "missing output makes the day a lower bound")
        assertNull(spend.usedUsd, "the lower bound must not be presented as complete spend")
    }

    @Test
    fun `historical torn streams enforce the same reported-input lower bound`(@TempDir tmp: Path) {
        val row = PerfRow(BOOT - 1, "error:upstream-failed", inputOnly, facts = PerfTurnFacts(model = MODEL))
        val owner = owner(tmp, listOf(row))
        val head = owner.forHead(HEAD, catalog)
        assertNotNull(head.admit(), "seeded input cannot disappear because output was not reported")
        assertNull(owner.spending(HEAD)!!.usedUsd)
    }
}
