package splice.codemode.nativehost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.NativeCodeModeRuntime
import splice.codemode.host.PoolLimits

class NativeCellAdmissionTest {
    @Test
    fun `settings that fit no script are refused with the smallest budget that works`() {
        val largeHeap = refused { NativeCodeModeRuntime(cellHeapMb = 12_288) }
        assertTrue("a 12288 MiB heap (quirks.code_mode_heap)" in largeHeap, largeHeap)
        assertTrue("at least 24768 MiB" in largeHeap, largeHeap)

        val smallBudget = refused { NativeCodeModeRuntime(limits = PoolLimits(memoryBudgetMb = 1_024)) }
        assertTrue("at least 1216 MiB" in smallBudget, smallBudget)
        assertTrue("quirks.code_mode_memory_mb is 1024" in smallBudget, smallBudget)

        val smallest = NativeCellAdmission(PoolLimits(memoryBudgetMb = 1_216), cellHeapMb = 512)
        assertEquals(1.0, smallest.measurements()["runtime_tool_capacity"])
    }

    private fun refused(open: () -> Unit): String =
        assertThrows(IllegalArgumentException::class.java) { open() }.message.orEmpty()
}
