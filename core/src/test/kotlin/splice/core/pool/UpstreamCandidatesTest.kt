package splice.core.pool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink

internal class UpstreamCandidatesTest {
    @Test
    fun `retired generations and earlier healthy epochs cannot claim a model slot`() {
        val config = UpstreamConfig("member", "http://192.0.2.1/v1")
        val pool = UpstreamPool("box", listOf(config), LogSink {})
        val old = pool.probeStates.single().identity
        pool.checked(old, healthy = true, said = "healthy")
        val initial = candidates(pool)
        val held = (pool.offer(initial, preferred = null) as UpstreamOffer.Held).lease
        assertTrue(initial.stillAllows(held))

        pool.checked(old, healthy = false, said = "down")
        pool.checked(old, healthy = true, said = "healthy")
        assertFalse(initial.stillAllows(held))
        assertEquals(UpstreamOffer.Unavailable, pool.offer(initial, preferred = null))
        held.release()
        val recovered = candidates(pool)

        pool.updateServers(emptyList())
        pool.updateServers(listOf(config))
        pool.checked(pool.probeStates.single().identity, healthy = true, said = "healthy")
        assertEquals(UpstreamOffer.Unavailable, pool.offer(recovered, preferred = null))
        val current = (pool.offer(candidates(pool), preferred = null) as UpstreamOffer.Held).lease
        assertEquals("member", current.name)
        current.release()
    }

    @Test
    fun `a translated turn turns its existing reservation into one eligible lease at the cap`() {
        val config = UpstreamConfig("member", "http://192.0.2.1/v1")
        val pool = UpstreamPool("box", listOf(config), LogSink {})
        pool.checked(pool.probeStates.single().identity, healthy = true, said = "healthy")
        val eligible = candidates(pool)
        assertTrue(pool.reserve("translated", 1))
        assertEquals(UpstreamOffer.Full, pool.offer(eligible, preferred = null))

        val leased = pool.offer(eligible, preferred = null, turn = "translated") as UpstreamOffer.Held
        assertEquals("member", leased.lease.name)
        assertEquals(UpstreamOffer.Full, pool.offer(eligible, preferred = null))
        leased.lease.release()
        val next = pool.offer(eligible, preferred = null) as UpstreamOffer.Held
        next.lease.release()
    }

    private fun candidates(pool: UpstreamPool): UpstreamCandidates {
        val checked = pool.probeStates.single()
        return UpstreamCandidates(mapOf(checked.identity to checkNotNull(checked.readyEpoch)))
    }
}
