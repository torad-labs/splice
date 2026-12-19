package splice.upstream.retry

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InflightGatePermitStateTest {
    @Test
    fun `release after retake acquires but before commit refunds the permit`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        assertEquals(0, gate.snapshot().inflight)

        slot.readingState.retakePermit(
            object : RetakePermitOps {
                override suspend fun acquire() = gate.retakePermit()
                override fun refund() = gate.returnUndelivered(null)
                override fun afterAcquired() {
                    assertEquals(1, gate.snapshot().inflight, "retake holds the permit before commit")
                    slot.release()
                }
            },
        )

        val after = gate.snapshot()
        assertEquals(0, after.inflight, "refunded permit must leave zero inflight")
        assertEquals(emptyList<Any>(), after.live)
        assertEquals(1L to 1L, after.traffic.acquired to after.traffic.released)
        gate.admittedSlot().release()
    }

    @Test
    fun `release while retake is queued refunds the permit when retake wakes`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        val holder = gate.admittedSlot()
        val retaking = async { slot.retakePermit() }
        yield()
        assertEquals(1, gate.snapshot().queued)

        slot.release()
        holder.release()
        retaking.await()

        val after = gate.snapshot()
        assertEquals(0, after.inflight)
        assertEquals(emptyList<Any>(), after.live)
        assertEquals(2L to 2L, after.traffic.acquired to after.traffic.released)
        gate.admittedSlot().release()
    }

    @Test
    fun `retake waits behind a full queue instead of bypassing maxInflight`() = runTest {
        val gate = InflightGate(maxInflight = { 1 }, maxQueued = { 1 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        val holder = gate.admittedSlot()
        val queued = async { gate.admittedSlot() }
        yield()
        assertEquals(1, gate.snapshot().queued)

        val retaking = async { slot.retakePermit() }
        yield()
        assertEquals(1, gate.snapshot().inflight, "retake must not exceed maxInflight")
        assertEquals(2, gate.snapshot().queued, "retake queues even when maxQueued is full")
        assertFalse(retaking.isCompleted)

        holder.release()
        val next = queued.await()
        assertEquals(1, gate.snapshot().inflight)
        assertFalse(retaking.isCompleted, "FIFO waiter precedes the retaking turn")

        next.release()
        retaking.await()
        assertEquals(1, gate.snapshot().inflight)
        slot.release()
        assertEquals(0, gate.snapshot().inflight)
    }

    @Test
    fun `release before yield reaches the gate never drops inflight below zero`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()

        assertTrue(synchronized(slot.readingState.ownership) { slot.readingState.markYielded() })
        slot.release()
        assertEquals(1, gate.snapshot().inflight, "release skipped decrement because permit was marked yielded")
        assertEquals(emptyList<Any>(), gate.snapshot().live)
        gate.yieldPermit()

        val after = gate.snapshot()
        assertEquals(0, after.inflight)
        assertEquals(1L to 1L, after.traffic.acquired to after.traffic.released)
        gate.admittedSlot().release()
    }

    @Test
    fun `cancelling a queued retake keeps the permit yielded for a later retake`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        val holder = gate.admittedSlot()

        val cancelled = async { slot.retakePermit() }
        yield()
        assertEquals(1, gate.snapshot().queued)
        cancelled.cancelAndJoin()
        assertEquals(0, gate.snapshot().queued)
        assertEquals(1, gate.snapshot().inflight)

        val retry = async { slot.retakePermit() }
        yield()
        assertEquals(1, gate.snapshot().queued)
        holder.release()
        retry.await()
        assertEquals(1, gate.snapshot().inflight)
        slot.release()
        assertEquals(0, gate.snapshot().inflight)
    }

    @Test
    fun `concurrent retakes acquire only one permit and a waiter retries if the leader cancels`() = runTest {
        val gate = InflightGate({ 2 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        val first = gate.admittedSlot()
        val second = gate.admittedSlot()

        val leader = async { slot.retakePermit() }
        yield()
        val follower = async { slot.retakePermit() }
        yield()
        assertEquals(1, gate.snapshot().queued, "concurrent retakes must share one queued attempt")

        leader.cancelAndJoin()
        yield()
        assertEquals(1, gate.snapshot().queued, "follower takes over after leader cancellation")
        first.release()
        follower.await()
        assertEquals(2, gate.snapshot().inflight)

        // Calling retake again while active is a no-op and never acquires another permit.
        slot.retakePermit()
        assertEquals(2, gate.snapshot().inflight)

        second.release()
        slot.release()
        assertEquals(0, gate.snapshot().inflight)
    }

    @Test
    fun `double yield and yield after release are no-ops`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()
        slot.yieldPermit()
        slot.yieldPermit()
        assertEquals(0, gate.snapshot().inflight)
        slot.retakePermit()
        assertEquals(1, gate.snapshot().inflight)
        slot.release()
        slot.yieldPermit()
        assertEquals(0, gate.snapshot().inflight)
    }

    @Test
    fun `retained reader preserves yielded permit ownership across original release`() = runTest {
        val gate = InflightGate({ 1 })
        val slot = gate.admittedSlot()
        val lease = slot.retain()
        slot.yieldPermit()
        slot.release()
        assertEquals(0, gate.snapshot().inflight)
        assertEquals(1, gate.snapshot().live.size, "reader keeps the slot listed")

        val other = gate.admittedSlot()
        other.release()
        assertEquals(0, gate.snapshot().inflight)

        lease.release()
        val after = gate.snapshot()
        assertEquals(0, after.inflight)
        assertEquals(emptyList<Any>(), after.live)
        assertEquals(2L to 2L, after.traffic.acquired to after.traffic.released)
    }
}
