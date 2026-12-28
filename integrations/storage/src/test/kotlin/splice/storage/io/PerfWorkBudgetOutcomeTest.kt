package splice.storage.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PerfWorkBudgetOutcomeTest {
    @Test
    fun `admission carries its own refusal after the process latest refusal changes`() {
        val first = PerfWorkBudget.acquireWithOutcome(Long.MAX_VALUE)
        val captured = requireNotNull(first.refusal)
        PerfWorkBudget.acquireWithOutcome(Long.MAX_VALUE - 1)

        assertNull(first.lease)
        assertEquals(Long.MAX_VALUE, captured.requestedBytes)
        assertEquals(Long.MAX_VALUE, first.refusal.requestedBytes)
        assertEquals(captured.accounting, first.refusal.accounting)
    }
}
