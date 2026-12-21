package splice.usage.observability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.LogSink
import splice.storage.io.PerfWorkBudget
import splice.usage.testing.WorkBudgetMark
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class PerfCleanupTest {
    @Test
    fun `ordinary close failure records the owner and later cleanup still runs`() {
        val cleanup = PerfCleanup(LogSink {})
        cleanup.run("first") { throw IOException("fixture") }
        var lastClosed = false
        cleanup.run("last") { lastClosed = true }
        assertTrue(lastClosed)
        assertEquals(listOf("cleanup_first"), cleanup.issues())
    }

    @Test
    fun `cleanup preserves cancellation and fatal errors`() {
        val cleanup = PerfCleanup(LogSink {})
        assertThrows(CancellationException::class.java) {
            cleanup.run("cancelled") { throw CancellationException("fixture") }
        }
        assertThrows(AssertionError::class.java) { cleanup.run("fatal") { throw AssertionError("fixture") } }
    }

    @Test
    fun `fatal or cancelled teardown releases later owned memory and preserves the first failure`() {
        val cleanup = PerfCleanup(LogSink {})
        for (failure in listOf(CancellationException("cancelled"), AssertionError("fatal"))) {
            val budget = WorkBudgetMark()
            val first = checkNotNull(PerfWorkBudget.acquire(1024))
            val last = checkNotNull(PerfWorkBudget.acquire(1024))
            val thrown = assertThrows(failure.javaClass) {
                cleanup.finish(
                    { first.close(); throw failure },
                    { throw IOException("later failure") },
                    { last.close() },
                )
            }
            assertSame(failure, thrown)
            budget.assertGivenBack()
            assertEquals("later failure", thrown.suppressed.single().message)
        }
    }
}
