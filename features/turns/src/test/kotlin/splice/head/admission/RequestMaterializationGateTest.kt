// NEW: weighted heap admission contracts, driven by held leases rather than timing.
package splice.head.admission

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import splice.core.memory.HeapBudget
import splice.core.memory.HeapWeights
import splice.upstream.TurnEnd
import splice.upstream.memory.JvmHeap

private const val MIB = 1024 * 1024L
private const val DAEMON_HEAP = 2048 * MIB

@OptIn(ExperimentalCoroutinesApi::class)
class RequestMaterializationGateTest {
    @Test
    fun `a root waiter wakes on child refund while root retains spare capacity`() =
        runTest(UnconfinedTestDispatcher()) {
            val root = HeapBudget(256, 100)
            val view = root.readShare()
            val held = requireNotNull(view.reserve(75))
            val gate = RequestMaterializationGate(heap = root)
            val waiting = async { gate.withLease(10) { "entered" } }
            try {
                assertEquals(25L, root.available.value, "the root has room, but not for this root reservation")
                assertFalse(waiting.isCompleted)
                held.close()
                assertEquals("entered", withTimeout(1_000) { waiting.await() })
                assertEquals(100L, root.available.value)
            } finally {
                waiting.cancelAndJoin()
                held.close()
                view.close()
            }
        }

    @Test
    fun `a small heap reserves half for resident memory`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(256 * MIB))
        val entered = everydayBodies(gate, 10) {
            assertEquals(1, it, "128 MiB admits nine 13 MiB materializations and the tenth waits")
        }
        assertEquals(10, entered)
    }

    @Test
    fun `an above-budget body is refused even when idle`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
        assertNull(gate.withLease(3) { "must not allocate beyond the budget" })
        assertNull(gate.tryWithLease(Long.MAX_VALUE) { "overflow must not enter" })
        assertEquals("fits", gate.tryWithLease(2) { "fits" })
    }

    @Test
    fun `fifty everyday bodies can materialize together`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(DAEMON_HEAP))
        val _ = everydayBodies(gate, 50) {
            assertEquals(0, it, "small requests must not inherit the full-body count cap")
        }
    }

    @Test
    fun `sixteen full bodies stay bounded by spare heap not request count`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(DAEMON_HEAP))
        assertEquals(1024 * MIB, gate.limitBytes())
        val bodyBytes = 32 * MIB
        assertEquals(208 * MIB, HeapWeights.request(bodyBytes))
        val release = CompletableDeferred<Unit>()
        var entered = 0
        val requests = List(16) {
            async {
                gate.withLease(bodyBytes) {
                    entered++
                    release.await()
                }
            }
        }
        val rounding = requireNotNull(gate.heap.reserve(gate.heap.available.value))
        try {
            // why: 4 x 208 = 832 MiB fits the 1024 MiB ledger; 5 x 208 = 1040 MiB does not.
            assertEquals(4, entered, "admissions are bounded by spare heap, not request count")
            assertEquals(0L, gate.heap.available.value, "materializations and rounding fill the ledger exactly")
            assertNull(gate.tryWithLease(1) { "no spare bytes" })
        } finally {
            release.complete(Unit)
            requests.forEach { it.await() }
            rounding.close()
        }
        assertEquals(16, entered, "queued full bodies eventually enter")
        assertEquals(gate.limitBytes(), gate.heap.available.value)
    }

    @Test
    fun `cancelling a waiting request does not consume heap bytes`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
        val release = CompletableDeferred<Unit>()
        val first = async { gate.withLease(2) { release.await() } }
        val waiting = async { gate.withLease(2) { error("cancelled waiter ran") } }
        waiting.cancelAndJoin()
        release.complete(Unit)
        first.await()
        assertEquals("free", gate.tryWithLease(2) { "free" })
    }

    @Test
    fun `failed materialization refunds its complete weight`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { gate.withLease(2) { error("decode failed") } }
        }
        assertEquals("free", gate.tryWithLease(2) { "free" })
    }

    @Test
    fun `odd byte weights round upward and fast-fail leases never wait for a busy gate`() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
            val release = CompletableDeferred<Unit>()
            val first = async { gate.withLease(1) { release.await() } }
            try {
                assertNull(gate.tryWithLease(1) { "two odd bodies exceed thirteen bytes" })
                assertNull(gate.tryWithLease(2) { "a body that fits an idle gate cannot enter this busy one" })
                assertNull(gate.tryWithLease(Long.MAX_VALUE) { "overflow cannot enter a busy gate" })
            } finally {
                release.complete(Unit)
                first.await()
            }
            assertEquals("fits", gate.tryWithLease(2) { "fits" }, "the same body enters once the first is gone")
        }

    @Test
    fun `retained request trees hold admission through turn end and release only once`() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
            var end: TurnEnd? = null
            val owner = MaterializationOwner { end = it }
            assertEquals("prepared", gate.withLease(2, owner) { "prepared" })
            assertNull(gate.tryWithLease(2) { "prepared request still live" })
            requireNotNull(end).ended()
            requireNotNull(end).ended()
            assertRefundedOnce(gate, "a double refund would admit")
        }

    @Test
    fun `failed decoding refunds even a loan already registered with its owner`() =
        runTest(UnconfinedTestDispatcher()) {
            val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
            var end: TurnEnd? = null
            val owner = MaterializationOwner { end = it }
            assertThrows(IllegalStateException::class.java) {
                kotlinx.coroutines.runBlocking {
                    gate.withLease<String>(2, owner) { error("synthetic decode failure") }
                }
            }
            assertEquals("free before refusal", gate.tryWithLease(2) { "free before refusal" })
            requireNotNull(end).ended()
            assertRefundedOnce(gate, "a later owner callback must not double refund")
        }

    @Test
    fun `failed owner registration refunds its lease`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(heap = HeapBudget(JvmHeap.limitBytes, 13))
        val owner = MaterializationOwner { error("owner registration failed") }
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { gate.withLease(2, owner) { "must not enter" } }
        }
        assertEquals("free", gate.tryWithLease(2) { "free" })
    }

    @Test
    fun `a configured budget cannot exceed spare JVM heap`() = runTest(UnconfinedTestDispatcher()) {
        val gate = RequestMaterializationGate(
            heapBudgetBytes = { Long.MAX_VALUE },
            heap = HeapBudget(DAEMON_HEAP, Long.MAX_VALUE),
        )
        assertEquals(1024 * MIB, gate.limitBytes())
        val bodyBytes = largestFittingBody(gate.limitBytes(), DAEMON_HEAP)
        val rounding = requireNotNull(gate.heap.reserve(gate.limitBytes() - HeapWeights.request(bodyBytes)))
        val release = CompletableDeferred<Unit>()
        val full = async { gate.withLease(bodyBytes) { release.await() } }
        try {
            assertEquals(0L, gate.heap.available.value, "the exact helper weight and rounding fill the spare heap")
            assertNull(gate.tryWithLease(1) { "the spare heap is fully reserved" })
        } finally {
            release.complete(Unit)
            full.await()
            rounding.close()
        }
        assertEquals("fits", gate.tryWithLease(bodyBytes) { "fits" })
        assertEquals("tiny fits", gate.tryWithLease(1) { "tiny fits" })
        assertEquals(gate.limitBytes(), gate.heap.available.value)
    }

    @Test
    fun `a budget raised while the daemon runs admits the next body the old one refused`() =
        runTest(UnconfinedTestDispatcher()) {
            // The daemon passes a reader over the live config, so this test moves what an operator's PATCH moves.
            var budget = HeapWeights.request(MIB)
            val gate = RequestMaterializationGate(
                heapBudgetBytes = { budget },
                heap = HeapBudget(DAEMON_HEAP, 512 * MIB),
            )
            assertEquals(budget, gate.limitBytes(), "the configured budget is under the ledger, so it is the ceiling")
            assertNull(gate.tryWithLease(2 * MIB) { "too large for the configured budget" })

            budget = HeapWeights.request(2 * MIB)

            assertEquals("admitted", gate.tryWithLease(2 * MIB) { "admitted" })
            assertEquals(budget, gate.limitBytes(), "the gate's ceiling followed the knob, on the gate already built")
            assertEquals(512 * MIB, gate.heap.available.value, "the admitted body's charge was refunded")
        }

    /** Asks for [count] 2 MiB bodies at once, holds each that enters open, hands [whileHeld] how many wait, then lets
     *  them all go. Answers how many entered in the end. */
    private suspend fun TestScope.everydayBodies(
        gate: RequestMaterializationGate,
        count: Int,
        whileHeld: (waiting: Int) -> Unit,
    ): Int {
        val release = CompletableDeferred<Unit>()
        var entered = 0
        val requests = List(count) {
            async {
                gate.withLease(2 * MIB) {
                    entered++
                    release.await()
                }
            }
        }
        try {
            whileHeld(count - entered)
        } finally {
            release.complete(Unit)
            requests.forEach { it.await() }
        }
        return entered
    }

    /** A two-byte body fills the thirteen-byte [gate] again: had its earlier loan been returned twice, one more body
     *  would fit beside it. */
    private suspend fun TestScope.assertRefundedOnce(gate: RequestMaterializationGate, admitted: String) {
        val release = CompletableDeferred<Unit>()
        val holder = async { gate.withLease(2) { release.await() } }
        try {
            assertNull(gate.tryWithLease(1) { admitted })
        } finally {
            release.complete(Unit)
            holder.await()
        }
    }

    private fun largestFittingBody(limit: Long, maximum: Long): Long {
        var lower = 0L
        var upper = maximum
        while (lower < upper) {
            val candidate = lower + (upper - lower + 1) / 2
            if (HeapWeights.request(candidate) <= limit) lower = candidate else upper = candidate - 1
        }
        return lower
    }
}
